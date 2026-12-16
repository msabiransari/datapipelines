package co.datapipelines.web.release

import co.datapipelines.application.dependencies.ReleaseDependencyFamilies
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.GroupingPolicy
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotionCapability
import co.datapipelines.dependencies.ReleaseCapability
import co.datapipelines.dependencies.TransferClassification
import co.datapipelines.pipeline.release.DependencySource
import co.datapipelines.pipeline.release.ReleaseFamily
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The DI-assembled registry refuses to start (#868 G1, #1290 P01a A1):
 * - a second descriptor for a registered key fails;
 * - a stray descriptor with no explicit declaration (`test_widget`) fails;
 * - a declared extension missing its descriptor fails;
 * - an explicitly declared extension with a matching descriptor is accepted by the same production assembly;
 * - managed lake table definitions (`lake_table_definition`) have zero production registration before P9.
 */
class DependencyFamilyRegistryWiringTest {
    private val context =
        ApplicationContextRunner().withUserConfiguration(
            ReleaseConfiguration::class.java,
            ReleaseWiringCollaborators::class.java,
        )

    @Test
    fun `a duplicate family descriptor bean refuses the context`() {
        context.withUserConfiguration(DuplicatePipeline::class.java).run { context ->
            startupMessages(context.startupFailure) shouldContain "duplicate family registration: pipeline"
        }
    }

    @Test
    fun `a non-production family descriptor bean refuses the context`() {
        context.withUserConfiguration(SyntheticFamily::class.java).run { context ->
            startupMessages(context.startupFailure) shouldContain "is not a production family"
        }
    }

    @Test
    fun `an explicitly declared extension is accepted while a stray descriptor is rejected`() {
        context.withUserConfiguration(DeclaredExtensionFamily::class.java).run { context ->
            context.startupFailure.shouldBeNull()
            val registry = context.getBean(FamilyRegistry::class.java)
            registry.keys shouldContain FamilyKey("test_widget")
            registry.keys shouldNotContain FamilyKey("lake_table_definition")
        }

        context.withUserConfiguration(DeclaredExtensionFamily::class.java, StrayExtensionFamily::class.java).run { context ->
            startupMessages(context.startupFailure) shouldContain "is not a declared family"
        }
    }

    @Test
    fun `an explicitly declared extension missing its descriptor refuses startup`() {
        context.withUserConfiguration(DeclarationOnlyExtension::class.java).run { context ->
            startupMessages(context.startupFailure) shouldContain "declared family missing graph descriptor: test_widget"
        }
    }

    private fun startupMessages(failure: Throwable?): String =
        generateSequence(failure.shouldNotBeNull()) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    @Configuration
    @Suppress("unused") // read by the context runner
    class DuplicatePipeline {
        @Bean
        fun secondPipelineFamily(): FamilyDescriptor<*> =
            ReleaseDependencyFamilies.descriptor(ReleaseFamily.PIPELINE, DependencySource { null }, StatementCeiling.NONE)
    }

    @Configuration
    @Suppress("unused") // read by the context runner
    class SyntheticFamily {
        @Bean
        fun widgetFamily(): FamilyDescriptor<*> {
            val pipeline = ReleaseDependencyFamilies.descriptor(ReleaseFamily.PIPELINE, DependencySource { null }, StatementCeiling.NONE)
            return FamilyDescriptor(
                key = FamilyKey("test_widget"),
                rootSelectors = pipeline.rootSelectors,
                capabilities = pipeline.capabilities,
                extractorSchemaVersion = pipeline.extractorSchemaVersion,
                provider = pipeline.provider,
                safeSummary = FamilyDescriptor.NO_SAFE_SUMMARY,
            )
        }
    }

    @Configuration
    @Suppress("unused") // read by the context runner
    class DeclarationOnlyExtension {
        @Bean
        fun widgetDeclaration(): PromotableFamilyDescriptor =
            PromotableFamilyDescriptor(
                key = FamilyKey("test_widget"),
                classification = TransferClassification.PORTABLE,
                capabilities = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT),
                rank = 7,
                label = "Test widget",
                pluralLabel = "Test widgets",
                supportedFormatVersions = setOf(1),
                errorPrefix = "test_widget",
                supportedPinTargets = setOf(FamilyKey.PIPELINE),
                groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
            )
    }

    @Configuration
    @Suppress("unused") // read by the context runner
    class DeclaredExtensionFamily {
        @Bean
        fun widgetDeclaration(): PromotableFamilyDescriptor = DeclarationOnlyExtension().widgetDeclaration()

        @Bean
        fun widgetFamily(): FamilyDescriptor<*> = SyntheticFamily().widgetFamily()
    }

    @Configuration
    @Suppress("unused") // read by the context runner
    class StrayExtensionFamily {
        @Bean
        fun strayFamily(): FamilyDescriptor<*> {
            val pipeline = ReleaseDependencyFamilies.descriptor(ReleaseFamily.PIPELINE, DependencySource { null }, StatementCeiling.NONE)
            return FamilyDescriptor(
                key = FamilyKey("stray_widget"),
                rootSelectors = pipeline.rootSelectors,
                capabilities = pipeline.capabilities,
                extractorSchemaVersion = pipeline.extractorSchemaVersion,
                provider = pipeline.provider,
                safeSummary = FamilyDescriptor.NO_SAFE_SUMMARY,
            )
        }
    }
}
