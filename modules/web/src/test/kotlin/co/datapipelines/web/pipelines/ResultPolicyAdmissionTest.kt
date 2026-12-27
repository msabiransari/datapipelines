package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.executor.RetentionBinding
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineReleaseService
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineValidationException
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.PipelineVersionConsumers
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ResultPolicyGate
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateLookup
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.pipeline.ValidationResult
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * Local result retention policy admission gates across release, restore, switchCurrent (400
 * `pipeline.validation.result_policy_invalid`) and import/promotion receipt (409
 * `pipeline.import.result_policy_conflict`, refused before persistence) (#1287, A.2).
 */
class ResultPolicyAdmissionTest {
    private val workspaceId = UUID.randomUUID()
    private val pipelineId = UUID.randomUUID()
    private val actorId = UUID.randomUUID()
    private val deserializer = PipelineDeserializer()

    private fun longPipelineJson(name: String = "finance/long_report"): String =
        """
        {
          "schema_version": 1,
          "name": "$name",
          "display_name": "Long Report",
          "description": "Report",
          "parameters": {},
          "settings": {"tempdb": {"engine": "H2"}, "result": {"retention": "LONG"}},
          "nodes": [
            {
              "id": "q",
              "description": "query",
              "type": "DQL",
              "source": "warehouse",
              "template": {"id": "t/q.sql", "version": 1},
              "depends_on": []
            }
          ]
        }
        """.trimIndent()

    private fun policyGate(policy: ResultRetentionPolicy): ResultPolicyGate =
        ResultPolicyGate { wsId, pipelineName, bodyHash, resultSettings ->
            policy.requireForReleaseOrActivation(wsId, pipelineName, bodyHash, resultSettings)
        }

    @Test
    fun `release prepare refuses unapproved LONG retention with 400 RESULT_POLICY_INVALID`() {
        val pipelines = mockk<PipelineRepository>()
        val validator = mockk<PipelineValidator>()
        val body = longPipelineJson()
        val parsed = deserializer.readOrThrow(body)
        val record = PipelineRecord(pipelineId, parsed.name, "Long", "d", actorId, null, Instant.EPOCH, Instant.EPOCH)
        val draft = PipelineVersionDetail(pipelineId, 1, PipelineVersionStatus.DRAFT, "h1", Instant.EPOCH, actorId)

        every { pipelines.findById(workspaceId, pipelineId) } returns record
        every { pipelines.findDraftDetail(workspaceId, pipelineId) } returns draft
        every { pipelines.findDraftBodySnapshot(workspaceId, pipelineId, 1) } returns PipelineRepository.DraftBodySnapshot(body, "h1")
        every { validator.validateOrThrow(parsed, workspaceId, any()) } returns parsed

        val releaseService =
            PipelineReleaseService(
                pipelines = pipelines,
                validator = validator,
                authoring = AuthoringGuard(true),
                dashboards = mockk<PipelineVersionConsumers>(relaxed = true),
                endpointVersions = mockk(relaxed = true),
                schedules = mockk(relaxed = true),
                resultPolicyGate = policyGate(ResultRetentionPolicy(ResultConfig())),
            )

        val ex =
            shouldThrow<DatapipelinesException> {
                releaseService.prepare(workspaceId, pipelineId, actor = actorId, overrideChecksReason = null)
            }
        ex.code shouldBe PipelineErrorCodes.Validation.RESULT_POLICY_INVALID
        ApiErrorCatalog.statusFor(ex.code) shouldBe HttpStatus.BAD_REQUEST
    }

    @Test
    fun `restoreVersion and switchCurrent refuse unapproved LONG retention before mutating persistence`() {
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val validator = mockk<PipelineValidator>()
        val body = longPipelineJson()
        val parsed = deserializer.readOrThrow(body)
        val record = PipelineRecord(pipelineId, parsed.name, "Long", "d", actorId, 1, Instant.EPOCH, Instant.EPOCH)
        val released = PipelineVersionDetail(pipelineId, 2, PipelineVersionStatus.RELEASED, "h2", Instant.EPOCH, actorId)
        val discarded = PipelineVersionDetail(pipelineId, 3, PipelineVersionStatus.DISCARDED, "h3", Instant.EPOCH, actorId)

        every { pipelines.findById(workspaceId, pipelineId) } returns record
        every { pipelines.findByIdAnyStatus(workspaceId, pipelineId) } returns record
        every { pipelines.findVersionDetail(workspaceId, pipelineId, 2) } returns released
        every { pipelines.findVersionDetail(workspaceId, pipelineId, 3) } returns discarded
        every { pipelines.findVersionBody(workspaceId, pipelineId, 2) } returns body
        every { pipelines.findVersionBody(workspaceId, pipelineId, 3) } returns body
        every { validator.validate(parsed, workspaceId) } returns ValidationResult.VALID

        val service =
            PipelineService(
                pipelines = pipelines,
                validator = validator,
                drafts = mockk(relaxed = true),
                releases = mockk(relaxed = true),
                authoring = AuthoringGuard(true),
                draftTemplates = mockk(relaxed = true),
                dashboards = mockk(relaxed = true),
                endpointVersions = mockk(relaxed = true),
                schedules = mockk(relaxed = true),
                coordination = mockk(relaxed = true),
                templateStatuses = TemplateVersionStatuses { _, _, _ -> PipelineVersionStatus.RELEASED },
                resultPolicyGate = policyGate(ResultRetentionPolicy(ResultConfig())),
            )

        val restoreEx =
            shouldThrow<DatapipelinesException> {
                service.restoreVersion(workspaceId, pipelineId, 3)
            }
        restoreEx.code shouldBe PipelineErrorCodes.Validation.RESULT_POLICY_INVALID
        ApiErrorCatalog.statusFor(restoreEx.code) shouldBe HttpStatus.BAD_REQUEST
        verify(exactly = 0) { pipelines.restoreVersion(any(), any(), any(), any()) }

        val switchEx =
            shouldThrow<DatapipelinesException> {
                service.switchCurrent(workspaceId, pipelineId, 2)
            }
        switchEx.code shouldBe PipelineErrorCodes.Validation.RESULT_POLICY_INVALID
        ApiErrorCatalog.statusFor(switchEx.code) shouldBe HttpStatus.BAD_REQUEST
        verify(exactly = 0) { pipelines.switchCurrent(any(), any(), any(), any()) }
    }

    @Test
    fun `import refuses unapproved LONG retention with 409 RESULT_POLICY_CONFLICT before any persistence`() {
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val validator = mockk<PipelineValidator>()
        every { validator.validate(any(), any()) } returns ValidationResult.VALID
        every { validator.writesManagedLake(any(), any()) } returns false

        val importService =
            PipelineImportService(
                pipelines = pipelines,
                validator = validator,
                orgContext = OrgContext.DEFAULTS,
                templates = stubTemplates(),
                resultRetentionPolicy = ResultRetentionPolicy(ResultConfig()),
            )

        val ex =
            shouldThrow<DatapipelinesException> {
                importService.import(longPipelineJson(), workspaceId, actorId)
            }
        ApiErrorCatalog.statusFor(ex.code) shouldBe HttpStatus.CONFLICT
        ex.code shouldBe PipelineErrorCodes.Import.RESULT_POLICY_CONFLICT
        verify(exactly = 0) { pipelines.create(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { pipelines.insertStepVersion(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `import admits LONG retention when target deployment has an approved binding`() {
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val validator = mockk<PipelineValidator>()
        val name = "finance/long_report"
        every { validator.validate(any(), any()) } returns ValidationResult.VALID
        every { validator.writesManagedLake(any(), any()) } returns false
        every { pipelines.findByName(workspaceId, name) } returns null
        every { pipelines.create(any(), any(), any(), any(), any(), any()) } returns
            PipelineRecord(pipelineId, name, "Long Report", "Report", actorId, 1, Instant.EPOCH, Instant.EPOCH)
        every { pipelines.recordManagedLakeWrites(any(), any(), any(), any(), any()) } returns 1

        val approvedConfig =
            ResultConfig(
                retentionBindings =
                    mapOf(
                        workspaceId to mapOf(name to RetentionBinding("approved", setOf(ResultRetentionProfile.LONG))),
                    ),
            )
        val importService =
            PipelineImportService(
                pipelines = pipelines,
                validator = validator,
                orgContext = OrgContext.DEFAULTS,
                templates = stubTemplates(),
                resultRetentionPolicy = ResultRetentionPolicy(approvedConfig),
            )

        val outcome = importService.import(longPipelineJson(name), workspaceId, actorId)
        outcome.record.name shouldBe name
        verify(exactly = 1) { pipelines.create(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a promotion step with unapproved LONG is refused 409 before any save or audit row`() {
        // Strict: a write the test did not expect has no answer and fails the call.
        val pipelines = mockk<PipelineRepository>()
        every { pipelines.computeBodyHash(any()) } returns STEP_HASH
        every { pipelines.findVersionDetail(workspaceId, pipelineId, 3) } returns null
        val audit = mockk<AuditLogger>()
        val imports =
            PipelineImportService(
                pipelines = pipelines,
                validator = mockk(),
                templates = stubTemplates(),
                resultRetentionPolicy = ResultRetentionPolicy(ResultConfig()),
            )
        val pipelinePort = PipelineStepPort(imports, pipelines, mockk())
        val baseRegistry =
            BuiltInPromotableFamilies.readOnlyRegistry(pipelines, mockk(), mockk(), mockk(), mockk(), mockk())
        val registry =
            PromotableFamilyRegistry.assemble(
                BuiltInPromotableFamilies.BEFORE_PAGES,
                baseRegistry.all.map { fam ->
                    if (fam.descriptor.key == FamilyKey.PIPELINE) {
                        StepPortSaveHooks.family<PipelineReleasedDef>({ pipelinePort }) {
                            PipelinePromotableFamily(pipelines, mockk(), it)
                        }
                    } else {
                        fam
                    }
                },
            )
        val families =
            listOf(FamilyKey.TEMPLATE, FamilyKey.PARAMETER_SET, FamilyKey.VISUALIZATION, FamilyKey.DASHBOARD, FamilyKey.API_ENDPOINT)
        val ports = families.map { key -> mockk<PromotionStepPort> { every { family } returns key } }
        val transactions = mockk<TransactionTemplate>()
        val inventory =
            mockk<PromotionInventoryService> {
                every { contextFor("acme") } returns WorkspaceContext(workspaceId, "acme")
                every { datasourceNames(workspaceId) } returns listOf("warehouse")
            }
        val receiver =
            PromotionReceiveService(
                inventory,
                PromotionStepFamilies(listOf(pipelinePort) + ports, registry.portableKeys.toSet(), registry),
                audit,
                transactions,
                authoringEnabled = false,
            )

        val refused = shouldThrow<DatapipelinesException> { receiver.applyPush(longStep(), promotionPeer()) }

        refused.code shouldBe PipelineErrorCodes.Import.RESULT_POLICY_CONFLICT
        ApiErrorCatalog.statusFor(refused.code) shouldBe HttpStatus.CONFLICT
        // The step never opened its transaction, and nothing but the reads above reached the repository.
        confirmVerified(audit, transactions)
        verify { pipelines.computeBodyHash(any()) }
        verify { pipelines.findVersionDetail(workspaceId, pipelineId, 3) }
        confirmVerified(pipelines)
    }

    private fun longStep(): PromotionWire.PushStep {
        val mapper = PipelineJson.objectMapper()
        val payload = mapper.readTree(longPipelineJson()) as ObjectNode
        payload.put("id", pipelineId.toString()).put("version", 3).put("body_hash", STEP_HASH)
        val entry =
            PromotionWire.StepEntry(
                identity = listOf(pipelineId.toString()),
                version = 3,
                bodyHash = STEP_HASH,
                payload = payload,
                pins =
                    listOf(
                        PromotionWire.StepPin(
                            family = "template",
                            identity = listOf("t/q.sql"),
                            version = 1,
                            bodyHash = "a".repeat(64),
                        ),
                    ),
            )
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = "acme",
                sourceEnv = "dev",
                operationId = UUID.randomUUID().toString(),
                stepId = 1,
                planSha256 = "0".repeat(64),
                family = "pipeline",
                formatVersion = 1,
                entries = listOf(entry),
                lakeReferences = emptyList(),
                stageRequired = false,
                payloadSha256 = "0".repeat(64),
            )
        val withPlan = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        return withPlan.copy(payloadSha256 = PromotionWireParser.payloadSha256(withPlan))
    }

    private fun promotionPeer() =
        AuthenticatedPrincipal(
            userId = actorId,
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    private fun stubTemplates(): TemplateDryRenderer =
        object : TemplateDryRenderer {
            override fun lookup(
                workspaceId: UUID,
                ref: TemplateRef,
            ): TemplateLookup = TemplateLookup.Found(Dialect.POSTGRES)

            override fun dryRender(
                workspaceId: UUID,
                ref: TemplateRef,
                context: Map<String, Any?>,
            ) = co.datapipelines.pipeline.DryRenderOutcome.Success

            override fun interpolatedParameters(
                workspaceId: UUID,
                ref: TemplateRef,
                declared: Set<String>,
                guarded: Set<String>,
            ): List<String> = emptyList()

            override fun boundParameters(
                workspaceId: UUID,
                ref: TemplateRef,
            ): List<String> = emptyList()
        }

    private companion object {
        val STEP_HASH = "c".repeat(64)
    }
}
