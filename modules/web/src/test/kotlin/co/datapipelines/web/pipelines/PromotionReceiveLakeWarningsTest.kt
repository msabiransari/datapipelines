package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.application.lake.LakeTableReference
import co.datapipelines.application.lake.RegisteredLakeTableAvailability
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.datasources.LakeRegisteredTable
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * #791 §A/§B / #1291 A1 on the RECEIVER: envelope v1 push parsed through [PromotionWireParser.parsePushBody],
 * applied by [PromotionReceiveService.applyPush] with the REAL [LakePromotionCheck] over a stubbed index and an
 * in-memory registry.
 */
class PromotionReceiveLakeWarningsTest {
    private val inventory = mockk<PromotionInventoryService>()
    private val auditLogger = mockk<AuditLogger>(relaxed = true)
    private val index = mockk<LakeReferenceIndexRepository>()
    private val pipelineRepo = mockk<PipelineRepository>()
    private val lakeRegistry = mutableMapOf<String, List<LakeRegisteredTable>>()
    private val pipelineId = UUID.randomUUID()
    private val landedVersion = ScannedVersion(WORKSPACE, ReleaseFamily.PIPELINE, pipelineId, 3)

    private val pipelinePort = mockk<PromotionStepPort> { every { family } returns FamilyKey.PIPELINE }
    private val familyRegistry: PromotableFamilyRegistry =
        BuiltInPromotableFamilies
            .readOnlyRegistry(
                pipelineRepo,
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
            ).let { base ->
                PromotableFamilyRegistry.assemble(
                    BuiltInPromotableFamilies.ALL,
                    base.all.map { fam ->
                        if (fam.descriptor.key == FamilyKey.PIPELINE) {
                            StepPortSaveHooks.family<PipelineReleasedDef>({ pipelinePort }) {
                                PipelinePromotableFamily(pipelineRepo, mockk(), it)
                            }
                        } else {
                            fam
                        }
                    },
                )
            }
    private val families =
        PromotionStepFamilies(
            listOf(pipelinePort) +
                listOf(
                    FamilyKey.TEMPLATE,
                    FamilyKey.PARAMETER_SET,
                    FamilyKey.VISUALIZATION,
                    FamilyKey.DASHBOARD,
                    FamilyKey.API_ENDPOINT,
                ).map { key ->
                    mockk<PromotionStepPort> { every { family } returns key }
                },
            familyRegistry.portableKeys.toSet(),
            familyRegistry,
        )

    private val service =
        PromotionReceiveService(
            inventory,
            families,
            auditLogger,
            TransactionTemplate(NoopTransactionManager()),
            authoringEnabled = false,
            lakeCheck = LakePromotionCheck(index, RegisteredLakeTableAvailability(LakeTableCatalog { lakeRegistry[it].orEmpty() })),
        )

    private val peer =
        AuthenticatedPrincipal(
            userId = WORKSPACE,
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    init {
        every { inventory.contextFor("acme") } returns WorkspaceContext(WORKSPACE, "acme")
        every { inventory.datasourceNames(WORKSPACE) } returns emptyList()
        every { pipelineRepo.computeBodyHash(any()) } returns HASH
        every { pipelinePort.read(WORKSPACE, any()) } answers {
            val entry = secondArg<PromotionStepShape.Entry>()
            StepItem(entry, HASH, entry.body.path("name").asText(), emptySet(), entry.body)
        }
        every { pipelinePort.checkNames(any(), any(), any()) } returns Unit
        every { pipelinePort.lockForSave(any(), any()) } returns Unit
        every { pipelinePort.keyCount(any(), any()) } returns null
        every { pipelinePort.missingDependency(any(), any()) } returns null
        every { pipelinePort.storedVersion(WORKSPACE, pipelineId.toString(), 3) } returns null
        every { pipelinePort.precheck(WORKSPACE, any(), WORKSPACE) } answers { secondArg() }
        every { pipelinePort.precheckWithStaged(WORKSPACE, any(), WORKSPACE, any()) } answers { secondArg() }
        every { pipelinePort.storedObject(WORKSPACE, pipelineId.toString()) } returns null
        every { pipelinePort.prepareRow(WORKSPACE, any(), false, WORKSPACE) } returns true
        every { pipelinePort.land(WORKSPACE, any(), WORKSPACE) } returns Unit
        every { pipelinePort.setPointer(WORKSPACE, any()) } returns true
        every { pipelinePort.landed(WORKSPACE, any()) } answers {
            LakePromotionCheck.Landed(landedVersion, secondArg<StepItem>().name)
        }
    }

    private fun register(
        datasource: String,
        vararg tables: LakeTableIdentity,
    ) {
        lakeRegistry[datasource] = tables.map { LakeRegisteredTable(it.namespace, it.table, "parquet", "s3://b/${it.table}", null, null) }
    }

    private fun receiverRow(
        resolved: LakeTableIdentity?,
        writtenTable: String = "events",
        writtenSchema: String? = null,
    ) = LakeTableReference(
        ordinal = 0,
        nodeId = "read_events",
        selector = null,
        templateId = "t/read.sql",
        templateVersion = 1,
        datasourceName = "lake_main",
        writtenCatalog = null,
        writtenSchema = writtenSchema,
        writtenTable = writtenTable,
        resolved = resolved,
        timeTravel = false,
        statementIndex = 0,
    )

    private fun pushStep(lakeReferencesJson: String): PromotionWire.PushStep {
        val raw =
            """
            {
              "envelope_version": 1,
              "workspace": "acme",
              "source_env": "dev",
              "operation_id": "$RUN_ID",
              "step_id": 1,
              "plan_sha256": "$HASH",
              "family": "pipeline",
              "format_version": 1,
              "entries": [{
                "identity": ["$pipelineId"],
                "version": 3,
                "body_hash": "$HASH",
                "payload": {
                  "schema_version": 1,
                  "id": "$pipelineId",
                  "name": "acme/lake/events_read",
                  "display_name": "Events Read",
                  "description": "",
                  "version": 3,
                  "body_hash": "$HASH",
                  "nodes": []
                },
                "pins": []
              }],
              "lake_references": $lakeReferencesJson,
              "stage_required": false,
              "payload_sha256": "$HASH"
            }
            """.trimIndent()
        val parsed = (PromotionWireParser.parsePushBody(raw.toByteArray()) as ParsedPushBody.DataStep).step
        val withPlan = parsed.copy(planSha256 = PromotionWireParser.planSha256(listOf(parsed)))
        return withPlan.copy(payloadSha256 = PromotionWireParser.payloadSha256(withPlan))
    }

    private fun senderRow(
        namespace: String,
        family: String = "pipeline",
        name: String = "acme/lake/events_read",
        table: String = "events",
        writtenSchema: String = "null",
    ) = """
        {"family": "$family", "name": "$name", "version": 3, "node_id": "read_events", "datasource": "lake_main",
         "written": {"catalog": null, "schema": $writtenSchema, "table": "$table"},
         "resolved": {"namespace": $namespace, "table": "$table"}}
        """.trimIndent()

    private fun auditDetails(): Map<String, Any?> {
        val details = mutableListOf<Map<String, Any?>>()
        verify { auditLogger.log(PromotionReceiveService.AUDIT_ACCEPTED, any(), any(), any(), any(), capture(details)) }
        return details.last()
    }

    private fun receiptOf(node: JsonNode): PromotionWire.StepReceipt =
        PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(node, PromotionWire.StepReceipt::class.java)

    @Test
    fun `empty lake_references array - compared, total 0`() {
        register("lake_main", NORTH)
        every { index.references(landedVersion) } returns listOf(receiverRow(NORTH))

        receiptOf(service.applyPush(pushStep("[]"), peer)).lakeWarnings shouldBe
            PromotionWire.LakeWarnings(compared = true, total = 0, rows = emptyList())
        auditDetails()["lake_compared"] shouldBe true
    }

    @Test
    fun `one differing row - the reply names sender and target, the audit counts 1`() {
        register("lake_main", SOUTH)
        every { index.references(landedVersion) } returns listOf(receiverRow(SOUTH))

        val node = service.applyPush(pushStep("[${senderRow("""["north"]""")}]"), peer)
        val applied = receiptOf(node)

        applied.lakeWarnings shouldBe
            PromotionWire.LakeWarnings(
                compared = true,
                total = 1,
                rows =
                    listOf(
                        PromotionWire.LakeWarning(
                            family = "pipeline",
                            name = "acme/lake/events_read",
                            version = 3,
                            nodeId = "read_events",
                            datasource = "lake_main",
                            written = PromotionWire.LakeWrittenName(null, null, "events"),
                            sender = PromotionWire.LakeIdentity(listOf("north"), "events"),
                            target = PromotionWire.LakeIdentity(listOf("south"), "events"),
                        ),
                    ),
            )
        auditDetails()["lake_compared"] shouldBe true
        auditDetails()["lake_warnings"] shouldBe 1
        node.path("lake_warnings") shouldBe
            PipelineJson.objectMapper().readTree(
                """{"compared":true,"total":1,"rows":[{"family":"pipeline","name":"acme/lake/events_read","version":3,""" +
                    """"node_id":"read_events","datasource":"lake_main","written":{"catalog":null,"schema":null,"table":"events"},""" +
                    """"sender":{"namespace":["north"],"table":"events"},"target":{"namespace":["south"],"table":"events"}}]}""",
            )
    }

    @Test
    fun `a sender row naming another workspace's object - no warning, and no row of that object in the reply`() {
        register("lake_main", SOUTH)
        every { index.references(landedVersion) } returns listOf(receiverRow(SOUTH))

        val node = service.applyPush(pushStep("[${senderRow("""["north"]""", name = "other/ws/secret_read")}]"), peer)

        receiptOf(node).lakeWarnings shouldBe PromotionWire.LakeWarnings(compared = true, total = 0, rows = emptyList())
        node.toString().contains("other/ws/secret_read") shouldBe false
    }

    @Test
    fun `an empty resolved namespace on a landed position refuses 400 before anything is written - no import, no audit`() {
        every { index.references(landedVersion) } returns listOf(receiverRow(NORTH))

        val refused = shouldThrow<ApiException> { service.applyPush(pushStep("[${senderRow("[]")}]"), peer) }

        refused.code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        refused.details shouldBe
            mapOf("reason" to "wrong_type", "path" to "lake_references[0].resolved.namespace", "expected" to "a non-empty array")
        refused.message shouldBe "'lake_references[0].resolved.namespace' must be a non-empty array."
        verify(exactly = 0) { pipelinePort.land(any(), any(), any()) }
        verify(exactly = 0) { auditLogger.log(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an empty resolved namespace on a row of an unknown family refuses the same 400, at its own index`() {
        val refused =
            shouldThrow<ApiException> {
                service.applyPush(pushStep("[${senderRow("""["north"]""")}, ${senderRow("[]", family = "notebook")}]"), peer)
            }
        refused.details["path"] shouldBe "lake_references[1].resolved.namespace"
        refused.details["reason"] shouldBe "wrong_type"
        verify(exactly = 0) { pipelinePort.land(any(), any(), any()) }
    }

    @Test
    fun `a null namespace segment is refused by the strict bind, never bound as a null the comparison would trip over`() {
        val refused = shouldThrow<ApiException> { pushStep("[${senderRow("[null]")}]") }

        refused.code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        refused.details["reason"] shouldBe "missing"
        refused.details["path"] shouldBe "lake_references[0].resolved.namespace[0]"
    }

    @Test
    fun `whitespace is not a defect - an absent table named with a space refuses 409 the same with and without references`() {
        val space = LakeTableIdentity(listOf(" "), "events")
        val spaceTable = LakeTableIdentity(listOf("north"), " ")
        listOf(
            Triple(space, "events", """[" "]"""),
            Triple(spaceTable, " ", """["north"]"""),
        ).forEach { (identity, table, namespace) ->
            val schema = identity.namespace.single()
            every { index.references(landedVersion) } returns listOf(receiverRow(identity, writtenTable = table, writtenSchema = schema))
            val rows =
                listOf("[]", "[${senderRow(namespace, table = table, writtenSchema = "\"$schema\"")}]").map { member ->
                    shouldThrow<DatapipelinesException> { service.applyPush(pushStep(member), peer) }
                        .also { it.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE }
                        .details["unavailable"]
                }
            rows[0] shouldBe rows[1]
            @Suppress("UNCHECKED_CAST")
            ((rows[0] as List<Map<String, Any?>>).single()["state"]) shouldBe "absent"
        }
    }

    @Test
    fun `unresolved bare name refuses 409 with no audit`() {
        every { index.references(landedVersion) } returns listOf(receiverRow(null))

        val refused = shouldThrow<DatapipelinesException> { service.applyPush(pushStep("[]"), peer) }

        refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE
        @Suppress("UNCHECKED_CAST")
        (refused.details["unavailable"] as List<Map<String, Any?>>).single()["state"] shouldBe "unresolved"
        verify(exactly = 0) { auditLogger.log(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a refusal of A thrown - the comparison is never reached, the index read once`() {
        every { index.references(landedVersion) } returns listOf(receiverRow(SOUTH))

        shouldThrow<DatapipelinesException> { service.applyPush(pushStep("[${senderRow("""["north"]""")}]"), peer) }
            .code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE
        verify(exactly = 1) { index.references(landedVersion) }
    }

    private class NoopTransactionManager : PlatformTransactionManager {
        override fun getTransaction(definition: TransactionDefinition?): TransactionStatus = SimpleTransactionStatus()

        override fun commit(status: TransactionStatus) = Unit

        override fun rollback(status: TransactionStatus) = Unit
    }

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("11111111-2222-3333-4444-555555555555")
        const val RUN_ID = "0b6c2f4e-1d3a-4c5b-8e7f-9a0b1c2d3e4f"
        val HASH = "a".repeat(64)
        val NORTH = LakeTableIdentity(listOf("north"), "events")
        val SOUTH = LakeTableIdentity(listOf("south"), "events")
    }
}
