package co.datapipelines.web.pipelines

import co.datapipelines.application.checks.PipelineCheckRunner
import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.application.lake.LakeTableReference
import co.datapipelines.application.lake.RegisteredLakeTableAvailability
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.datasources.LakeRegisteredTable
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.parameters.ParameterSetPromotion
import co.datapipelines.web.requestlimits.StrictRequestBodies
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.annotation.JsonProperty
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
import java.time.Instant
import java.util.UUID

/**
 * #791 §A/§B on the RECEIVER (model: [PromotionReceiveSetsOrderTest]): the batch is bound through the route's own
 * strict binder from JSON, applied by the real service with the REAL [LakePromotionCheck] over a stubbed index and an
 * in-memory registry, and the reply, the audit row's details and the refusals are read. The index stub is the
 * receiver's own scan of the version this push landed; the sender's list is only ever the request.
 */
class PromotionReceiveLakeWarningsTest {
    private val mapper = PipelineJson.objectMapper()
    private val inventory = mockk<PromotionInventoryService>()
    private val pipelineImportService = mockk<PipelineImportService>()
    private val templateImportService = mockk<TemplateImportService>()
    private val auditLogger = mockk<AuditLogger>(relaxed = true)
    private val index = mockk<LakeReferenceIndexRepository>()
    private val registry = mutableMapOf<String, List<LakeRegisteredTable>>()
    private val pipelineId = UUID.randomUUID()
    private val landedVersion = ScannedVersion(WORKSPACE, ReleaseFamily.PIPELINE, pipelineId, 3)

    private val service =
        PromotionReceiveService(
            inventory,
            pipelineImportService,
            templateImportService,
            auditLogger,
            TransactionTemplate(NoopTransactionManager()),
            authoringEnabled = false,
            endpointPromotion = mockk<EndpointPromotion>(relaxed = true),
            checkRunner = mockk<PipelineCheckRunner>(relaxed = true),
            parameterSetPromotion = mockk<ParameterSetPromotion>(),
            visualizationPromotion = mockk(),
            dashboardPromotion = mockk(),
            visualizationConfig = co.datapipelines.visualization.VisualizationConfig(),
            lakeCheck = LakePromotionCheck(index, RegisteredLakeTableAvailability(LakeTableCatalog { registry[it].orEmpty() })),
        )

    private val peer =
        AuthenticatedPrincipal(
            userId = WORKSPACE,
            email = "dpk_peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "dpk_PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    init {
        every { inventory.contextFor("acme") } returns WorkspaceContext(WORKSPACE, "acme")
        every { pipelineImportService.import(any(), WORKSPACE, WORKSPACE) } answers {
            val body = mapper.readTree(firstArg<String>())
            PipelineImportService.Imported(
                PipelineRecord(
                    id = pipelineId,
                    name = body.path("name").asText(),
                    displayName = "p",
                    description = "",
                    ownerId = WORKSPACE,
                    currentVersion = body.path("version").asInt(),
                    createdAt = Instant.EPOCH,
                    updatedAt = Instant.EPOCH,
                ),
                "{}",
                false,
                body.path("version").asInt(),
            )
        }
    }

    private fun register(
        datasource: String,
        vararg tables: LakeTableIdentity,
    ) {
        registry[datasource] = tables.map { LakeRegisteredTable(it.namespace, it.table, "parquet", "s3://b/${it.table}", null, null) }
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

    /** The batch JSON, with [lakeReferences] spliced in verbatim as the member's value (null = the member absent). */
    private fun batch(lakeReferences: String?): PromotionWire.Batch {
        val member = lakeReferences?.let { """, "lake_references": $it""" }.orEmpty()
        val json =
            """
            {"source_env": "dev", "key_fingerprint": "fp", "workspace": "acme",
             "pipelines": [{"name": "acme/lake/events_read", "version": 3}]$member}
            """.trimIndent()
        return StrictRequestBodies.bind(mapper.readTree(json), PromotionWire.Batch::class.java)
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

    /** The details of the LAST accepted audit row (a case may apply twice). */
    private fun auditDetails(): Map<String, Any?> {
        val details = mutableListOf<Map<String, Any?>>()
        verify { auditLogger.log(PromotionReceiveService.AUDIT_ACCEPTED, any(), any(), any(), any(), capture(details)) }
        return details.last()
    }

    @Test
    fun `member absent, and member null - not compared, audit lake_compared false and lake_warnings 0`() {
        register("lake_main", NORTH)
        every { index.references(landedVersion) } returns listOf(receiverRow(NORTH))

        listOf(null, "null").forEach { member ->
            val applied = service.apply(batch(member), peer)
            applied.lakeWarnings shouldBe PromotionWire.LakeWarnings(compared = false, total = 0, rows = emptyList())
            auditDetails()["lake_compared"] shouldBe false
            auditDetails()["lake_warnings"] shouldBe 0
        }
    }

    @Test
    fun `member empty array - compared, total 0`() {
        register("lake_main", NORTH)
        every { index.references(landedVersion) } returns listOf(receiverRow(NORTH))

        service.apply(batch("[]"), peer).lakeWarnings shouldBe PromotionWire.LakeWarnings(compared = true, total = 0, rows = emptyList())
        auditDetails()["lake_compared"] shouldBe true
    }

    @Test
    fun `one differing row - the reply names sender and target, the audit counts 1`() {
        register("lake_main", SOUTH)
        every { index.references(landedVersion) } returns listOf(receiverRow(SOUTH))

        val applied = service.apply(batch("[${senderRow("""["north"]""")}]"), peer)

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
        mapper.readTree(mapper.writeValueAsString(applied)).path("lake_warnings").toString() shouldBe
            """{"compared":true,"total":1,"rows":[{"family":"pipeline","name":"acme/lake/events_read","version":3,""" +
            """"node_id":"read_events","datasource":"lake_main","written":{"catalog":null,"schema":null,"table":"events"},""" +
            """"sender":{"namespace":["north"],"table":"events"},"target":{"namespace":["south"],"table":"events"}}]}"""
    }

    @Test
    fun `a sender row naming another workspace's object - no warning, and no row of that object in the reply`() {
        register("lake_main", SOUTH)
        every { index.references(landedVersion) } returns listOf(receiverRow(SOUTH))

        val applied = service.apply(batch("[${senderRow("""["north"]""", name = "other/ws/secret_read")}]"), peer)

        applied.lakeWarnings shouldBe PromotionWire.LakeWarnings(compared = true, total = 0, rows = emptyList())
        mapper.writeValueAsString(applied).contains("other/ws/secret_read") shouldBe false
    }

    @Test
    fun `an empty resolved namespace on a landed position refuses 400 before anything is written - no import, no audit`() {
        every { index.references(landedVersion) } returns listOf(receiverRow(NORTH))

        val refused = shouldThrow<ApiException> { service.apply(batch("[${senderRow("[]")}]"), peer) }

        refused.code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        refused.details shouldBe
            mapOf("reason" to "wrong_type", "path" to "lake_references[0].resolved.namespace", "expected" to "a non-empty array")
        refused.message shouldBe "'lake_references[0].resolved.namespace' must be a non-empty array."
        verify(exactly = 0) { pipelineImportService.import(any(), any(), any()) }
        verify(exactly = 0) { templateImportService.import(any(), any(), any()) }
        verify(exactly = 0) { auditLogger.log(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an empty resolved namespace on a row of an unknown family refuses the same 400, at its own index`() {
        val refused =
            shouldThrow<ApiException> {
                service.apply(batch("[${senderRow("""["north"]""")}, ${senderRow("[]", family = "notebook")}]"), peer)
            }
        refused.details["path"] shouldBe "lake_references[1].resolved.namespace"
        refused.details["reason"] shouldBe "wrong_type"
        verify(exactly = 0) { pipelineImportService.import(any(), any(), any()) }
    }

    @Test
    fun `a null namespace segment is refused by the strict bind, never bound as a null the comparison would trip over`() {
        val refused = shouldThrow<ApiException> { batch("[${senderRow("[null]")}]") }

        refused.code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        refused.details["reason"] shouldBe "missing"
        refused.details["path"] shouldBe "lake_references[0].resolved.namespace[0]"
    }

    @Test
    fun `whitespace is not a defect - an absent table named with a space refuses 409 the same with and without the list`() {
        val space = LakeTableIdentity(listOf(" "), "events")
        val spaceTable = LakeTableIdentity(listOf("north"), " ")
        listOf(
            Triple(space, "events", """[" "]"""),
            Triple(spaceTable, " ", """["north"]"""),
        ).forEach { (identity, table, namespace) ->
            val schema = identity.namespace.single()
            every { index.references(landedVersion) } returns listOf(receiverRow(identity, writtenTable = table, writtenSchema = schema))
            val rows =
                listOf(null, "[${senderRow(namespace, table = table, writtenSchema = "\"$schema\"")}]").map { member ->
                    shouldThrow<DatapipelinesException> { service.apply(batch(member), peer) }
                        .also { it.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE }
                        .details["unavailable"]
                }
            rows[0] shouldBe rows[1]
            @Suppress("UNCHECKED_CAST")
            ((rows[0] as List<Map<String, Any?>>).single()["state"]) shouldBe "absent"
        }
    }

    @Test
    fun `member ABSENT and the check refusing - the refusal of A leaves apply, the bare name it cannot resolve`() {
        every { index.references(landedVersion) } returns listOf(receiverRow(null))

        val refused = shouldThrow<DatapipelinesException> { service.apply(batch(null), peer) }

        refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE
        @Suppress("UNCHECKED_CAST")
        (refused.details["unavailable"] as List<Map<String, Any?>>).single()["state"] shouldBe "unresolved"
        verify(exactly = 0) { auditLogger.log(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a refusal of A thrown - the comparison is never reached, the index read once`() {
        every { index.references(landedVersion) } returns listOf(receiverRow(SOUTH))

        shouldThrow<DatapipelinesException> { service.apply(batch("[${senderRow("""["north"]""")}]"), peer) }
            .code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE
        verify(exactly = 1) { index.references(landedVersion) }
    }

    @Test
    fun `old shapes - today's request binds with lakeReferences null, and today's Batch binds the new request member for member`() {
        batch(null).lakeReferences shouldBe null

        val withMember = mapper.readTree(BATCH_JSON.replace("}]}", """}], "lake_references": [${senderRow("""["north"]""")}]}"""))
        val without = mapper.readTree(BATCH_JSON)
        withMember.has("lake_references") shouldBe true

        val legacyNew = StrictRequestBodies.bind(withMember, LegacyBatch::class.java)
        val legacyOld = StrictRequestBodies.bind(without, LegacyBatch::class.java)

        legacyNew.sourceEnv shouldBe legacyOld.sourceEnv
        legacyNew.keyFingerprint shouldBe legacyOld.keyFingerprint
        legacyNew.workspace shouldBe legacyOld.workspace
        legacyNew.templates shouldBe legacyOld.templates
        legacyNew.pipelines shouldBe legacyOld.pipelines
        legacyNew.endpoints shouldBe legacyOld.endpoints
        legacyNew.parameterSets shouldBe legacyOld.parameterSets
        legacyNew.visualizations shouldBe legacyOld.visualizations
        legacyNew.dashboards shouldBe legacyOld.dashboards
        legacyNew.pipelines.size shouldBe 1
        legacyNew.endpoints.size shouldBe 1
    }

    /** Today's nine-member `Batch`, copied with its annotation: the binder an older receiver carries. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    data class LegacyBatch(
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("key_fingerprint") @get:JsonProperty("key_fingerprint") @param:JsonProperty("key_fingerprint")
        val keyFingerprint: String,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: List<com.fasterxml.jackson.databind.JsonNode> = emptyList(),
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: List<com.fasterxml.jackson.databind.JsonNode> = emptyList(),
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        val endpoints: List<PromotionWire.EndpointEntry> = emptyList(),
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: List<com.fasterxml.jackson.databind.JsonNode> = emptyList(),
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: List<com.fasterxml.jackson.databind.JsonNode> = emptyList(),
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: List<com.fasterxml.jackson.databind.JsonNode> = emptyList(),
    )

    private class NoopTransactionManager : PlatformTransactionManager {
        override fun getTransaction(definition: TransactionDefinition?): TransactionStatus = SimpleTransactionStatus()

        override fun commit(status: TransactionStatus) = Unit

        override fun rollback(status: TransactionStatus) = Unit
    }

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val NORTH = LakeTableIdentity(listOf("north"), "events")
        val SOUTH = LakeTableIdentity(listOf("south"), "events")

        /** Every arm populated, so "each member equals" compares something in each. */
        const val BATCH_JSON =
            """{"source_env": "dev", "key_fingerprint": "fp", "workspace": "acme", "templates": [{"id": "t"}],
            "pipelines": [{"name": "p", "version": 3}], "parameter_sets": [{"name": "s"}], "visualizations": [{"name": "v"}],
            "dashboards": [{"name": "d"}], "endpoints": [{"path": "/a", "pipeline": "p"}]}"""
    }
}
