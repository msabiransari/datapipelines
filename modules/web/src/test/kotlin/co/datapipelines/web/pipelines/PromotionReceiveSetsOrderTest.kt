package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.ParameterSetPromotableFamily
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.ParameterSetService
import co.datapipelines.web.parameters.ParameterSetPromotion
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionTemplate

/**
 * #302 (record §18 C36), kept by #523/#1291 on ONE set step: a set's §4 VALIDATION — its selector probe leases a customer
 * connection — runs BEFORE the step's transaction opens, and the set's landing inside it.
 */
class PromotionReceiveSetsOrderTest {
    private val calls = mutableListOf<String>()
    private val inventory = mockk<PromotionInventoryService>()
    private val promotion = mockk<ParameterSetPromotion>()
    private val sets = mockk<ParameterSetService>(relaxed = true)
    private val repository = mockk<ParameterSetRepository>()
    private val peer =
        AuthenticatedPrincipal(
            userId = UUID,
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    private val setPort = ParameterSetStepPort(promotion, sets, repository)
    private val registry: PromotableFamilyRegistry =
        BuiltInPromotableFamilies
            .readOnlyRegistry(
                mockk(relaxed = true),
                mockk(relaxed = true),
                repository,
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
            ).let { base ->
                PromotableFamilyRegistry.assemble(
                    BuiltInPromotableFamilies.BEFORE_PAGES,
                    base.all.map { fam ->
                        if (fam.descriptor.key == FamilyKey.PARAMETER_SET) {
                            StepPortSaveHooks.family({ setPort }) { ParameterSetPromotableFamily(repository, mockk(), it) }
                        } else {
                            fam
                        }
                    },
                )
            }

    /** The real set port over doubles of the set family's code; the other five ports are strict: a set step never reaches them. */
    private val families =
        PromotionStepFamilies(
            listOf(setPort) +
                listOf(
                    FamilyKey.TEMPLATE,
                    FamilyKey.PIPELINE,
                    FamilyKey.VISUALIZATION,
                    FamilyKey.DASHBOARD,
                    FamilyKey.API_ENDPOINT,
                ).map { key ->
                    mockk<PromotionStepPort> { every { family } returns key }
                },
            registry.portableKeys.toSet(),
            registry,
        )

    private val service =
        PromotionReceiveService(
            inventory,
            families,
            mockk<AuditLogger>(relaxed = true),
            // Run the callback directly; the ORDER is what this suite pins.
            TransactionTemplate(NoopTransactionManager(calls)),
            authoringEnabled = false,
            exposureClassifier = receiverExposure(),
        )

    @Test
    fun `a set step validates its set before the transaction opens, then lands it inside`() {
        every { inventory.contextFor("acme") } returns co.datapipelines.auth.WorkspaceContext(UUID, "acme")
        every { inventory.datasourceNames(UUID) } returns emptyList()
        every { inventory.retainedUnderLock(UUID, FamilyKey.PARAMETER_SET) } returns
            RetainedExposure.Complete("a".repeat(64), emptyMap())
        val body = ParameterSetBody(displayName = "Set")
        val bound = ParameterSetPromotion.Bound(SET_ID, "acme/set", 1, HASH, null, body)
        every { promotion.bind(any()) } returns bound
        every { sets.stepHash(any(), any()) } returns HASH
        every { repository.computeBodyHash(any()) } returns HASH
        every { repository.findVersionDetail(UUID, SET_ID, 1) } returns null
        every { repository.findRecord(UUID, SET_ID) } returns null
        every { promotion.validateBound(listOf(bound), UUID) } answers {
            calls += "validate"
            listOf(ParameterSetPromotion.Validated(bound, body))
        }
        every { sets.landStepValidated(UUID, any(), UUID) } answers { calls += "sets" }

        val payload =
            JsonNodeFactory.instance.objectNode().apply {
                put("id", SET_ID.toString())
                put("name", "acme/set")
                put("display_name", "Set")
                put("version", 1)
                put("body_hash", HASH)
                putArray("parameters")
            }
        val entry =
            PromotionWire.StepEntry(
                identity = listOf(SET_ID.toString()),
                version = 1,
                bodyHash = HASH,
                payload = payload,
                pins = emptyList(),
            )
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = "acme",
                sourceEnv = "dev",
                operationId = RUN_ID,
                stepId = 1,
                planSha256 = HASH,
                family = "parameter_set",
                formatVersion = 1,
                entries = listOf(entry),
                lakeReferences = emptyList(),
                stageRequired = false,
                payloadSha256 = HASH,
            )
        val withPlan = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        val push = withPlan.copy(payloadSha256 = PromotionWireParser.payloadSha256(withPlan))
        service.applyPush(push, peer)

        // `validate` (the probe — a customer connection) BEFORE the transaction opens; the landing inside it.
        calls shouldBe listOf("validate", "transaction", "sets")
    }

    private companion object {
        val UUID: java.util.UUID = java.util.UUID.fromString("11111111-2222-3333-4444-555555555555")
        val SET_ID: java.util.UUID = java.util.UUID.fromString("5e7a0000-0000-4000-8000-000000000001")
        const val RUN_ID = "0b6c2f4e-1d3a-4c5b-8e7f-9a0b1c2d3e4f"
        val HASH = "a".repeat(64)

        /** No real transaction: the callback runs inline, the ORDER is what this suite pins. */
        private class NoopTransactionManager(
            private val calls: MutableList<String>,
        ) : PlatformTransactionManager {
            override fun getTransaction(definition: TransactionDefinition?): TransactionStatus {
                calls += "transaction"
                return SimpleTransactionStatus()
            }

            override fun commit(status: TransactionStatus) = Unit

            override fun rollback(status: TransactionStatus) = Unit
        }
    }
}
