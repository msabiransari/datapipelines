package co.datapipelines.promotionfixture

import co.datapipelines.dependencies.ExtensionFixtureRecord
import co.datapipelines.dependencies.ExtensionFixtureSpec
import co.datapipelines.dependencies.ExtensionStorageAdapterFactory
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.LocalRequirement
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PortableDigests
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import java.nio.charset.StandardCharsets

/**
 * `ServiceLoader` entry point exposing [CompositeRuleFamily] to generic extension harnesses on test classpaths
 * (`META-INF/services/co.datapipelines.dependencies.PromotableExtensionTestSpi`).
 */
class CompositeRuleExtensionSpi : PromotableExtensionTestSpi {
    override fun declaration(): PromotableFamilyDescriptor = CompositeRuleFamily.DESCRIPTOR

    override fun createFamily(storageFactory: ExtensionStorageAdapterFactory): PromotableFamily<*> = CompositeRuleFamily(storageFactory)

    override fun createGraphDescriptor(storage: ExtensionStorageBridge): FamilyDescriptor<*> = CompositeRuleFamily.graphDescriptor(storage)

    override fun fixtureSpec(): ExtensionFixtureSpec {
        val sampleHash = "1".repeat(HASH_HEX_LENGTH)
        val recA1 =
            CompositeRuleDefinition(
                namespace = "a/b",
                ruleCode = "c",
                displayName = "Rule A/B :: C",
                version = 1,
                pipelineName = "orders_etl",
                pipelineVersion = 2,
                pipelineBodyHash = sampleHash,
                datasourceName = "warehouse_pg",
                expression = "amount > 0",
            )
        val recA2 =
            recA1.copy(
                version = 2,
                expression = "amount >= 10",
            )
        val recB1 =
            CompositeRuleDefinition(
                namespace = "a",
                ruleCode = "b/c",
                displayName = "Rule A :: B/C",
                version = 1,
                pipelineName = "orders_etl",
                pipelineVersion = 2,
                pipelineBodyHash = sampleHash,
                datasourceName = "warehouse_pg",
                expression = "status == 'PAID'",
            )
        val localFieldSample =
            (
                """{"namespace":"a/b","rule_code":"c","display_name":"Bad","version":1,""" +
                    """"pipeline_name":"orders_etl","pipeline_version":2,"pipeline_body_hash":"$sampleHash",""" +
                    """"datasource_name":"warehouse_pg","expression":"x > 0","local_secret":"forbidden"}"""
            ).toByteArray(StandardCharsets.UTF_8)

        return ExtensionFixtureSpec(
            tableName = "promotion_ext_composite_rules",
            versionsTableName = "promotion_ext_composite_rule_versions",
            ambiguousKeyPair = LogicalObjectKey.of("a/b", "c") to LogicalObjectKey.of("a", "b/c"),
            sampleRecords = listOf(recA1, recA2, recB1).map(::toFixtureRecord),
            localFieldRejectionSample = localFieldSample,
            unsupportedFormatVersion = 2,
        )
    }

    private companion object {
        const val HASH_HEX_LENGTH = 64
    }

    private fun toFixtureRecord(def: CompositeRuleDefinition): ExtensionFixtureRecord =
        ExtensionFixtureRecord(
            key = def.logicalKey,
            name = def.logicalName,
            displayName = def.displayName,
            version = def.version,
            formatVersion = CompositeRuleFamily.FORMAT_V1,
            payloadBytes = CompositeRuleCodec.encode(def),
            expectedBodyHash = PortableDigests.sha256Hex(CompositeRuleCodec.canonicalDigestInput(def)),
            pinnedPipelineName = def.pipelineName,
            pinnedPipelineVersion = def.pipelineVersion,
            localRequirement = LocalRequirement(LocalRequirement.KIND_DATASOURCE, def.datasourceName),
        )
}
