package co.datapipelines.web.release

import co.datapipelines.application.dependencies.ReleaseDependencyFamilies
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.pipeline.release.DependencySource
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.web.pipelines.InMemoryExtensionBridge
import co.datapipelines.web.pipelines.PromotionStepFamilies
import co.datapipelines.web.release.PromotionProductionWiring.withDeclaration
import co.datapipelines.web.release.PromotionProductionWiring.withExtension
import co.datapipelines.web.release.PromotionProductionWiring.withGraph
import co.datapipelines.web.release.PromotionProductionWiring.withProvider
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.ServiceLoader

/**
 * One startup authority for release, graph and promotion (#868 G1, #1290 P01a A1), over the application's own composition
 * ([PromotionProductionWiring]): the eight System families start; a complete extension — declaration, provider able to save
 * and graph descriptor — starts and is registered everywhere; anything less, or anything doubled, refuses the context with
 * the family it is about. Managed lake table definitions are registered nowhere before P9.
 */
class DependencyFamilyRegistryWiringTest {
    private val production = PromotionProductionWiring.context()
    private val spi = ServiceLoader.load(PromotableExtensionTestSpi::class.java).single()
    private val bridge = InMemoryExtensionBridge(spi.declaration().key)
    private val extension =
        spi.createFamily(
            co.datapipelines.application.promotion.StandardVersionedAdapter
                .factoryForBridge(bridge),
        )
    private val graph = spi.createGraphDescriptor(bridge)
    private val key = spi.declaration().key

    @Test
    fun `production registers eight portable and two local-only families in one authority`() {
        production.run { context ->
            context.startupFailure.shouldBeNull()
            val promotable = context.getBean(PromotableFamilyRegistry::class.java)
            val dependencies = context.getBean(FamilyRegistry::class.java)

            promotable.portableKeys shouldContainExactly PORTABLE
            promotable.portable.map { it.descriptor.rank } shouldContainExactly ((1..6).toList() + listOf(8, 9))
            promotable.localOnlyKeys shouldBe setOf(FamilyKey.SCHEDULE, FamilyKey.DATASOURCE)
            dependencies.keys shouldBe promotable.keys
            dependencies[LAKE].shouldBeNull()
            promotable[LAKE].shouldBeNull()
            promotable.portable.forEach { family -> withClue(family.descriptor.key) { family.storage?.isSaveCapable shouldBe true } }

            val steps = context.getBean(PromotionStepFamilies::class.java)
            PORTABLE.forEach { steps.of(it).family shouldBe it }
        }
    }

    @Test
    fun `a complete extension is registered in all three places`() {
        production.withExtension(spi).run { context ->
            context.startupFailure.shouldBeNull()
            val promotable = context.getBean(PromotableFamilyRegistry::class.java)
            promotable.portableKeys shouldContainExactly PORTABLE.take(6) + key + PORTABLE.drop(6)
            promotable.rankOf(key) shouldBe 7
            context.getBean(FamilyRegistry::class.java).keys shouldBe promotable.keys
            context.getBean(PromotionStepFamilies::class.java).of(key).family shouldBe key
        }
    }

    @Test
    fun `an extension that is not complete refuses startup with what it lacks`() {
        production.withDeclaration(spi.declaration()).withGraph(graph) refusesWith "declared family missing provider: $key"
        production.withDeclaration(spi.declaration()).withProvider(extension) refusesWith
            "declared family missing graph descriptor: $key"
        production.withGraph(graph) refusesWith "undeclared graph descriptor: $key"
        production.withProvider(extension) refusesWith "undeclared family provider: $key"
    }

    @Test
    fun `a provider that cannot save refuses startup`() {
        production
            .withDeclaration(spi.declaration())
            .withProvider(ReadOnlyFamily(extension))
            .withGraph(graph) refusesWith "read-only storage port"
    }

    @Test
    fun `a repeated key or rank refuses startup`() {
        production.withUserConfiguration(DuplicatePipeline::class.java) refusesWith "duplicate family registration: pipeline"
        production
            .withExtension(spi)
            .withBean("again", PromotableFamilyDescriptor::class.java, { spi.declaration() }) refusesWith
            "duplicate family declaration: $key"
        val claimsRankThree = spi.declaration().copy(rank = 3)
        production.withDeclaration(claimsRankThree).withProvider(extension).withGraph(graph) refusesWith "duplicate family rank 3"
    }

    @Test
    fun `a slice without promotion still refuses a graph-only extension`() {
        val slice =
            ApplicationContextRunner().withUserConfiguration(
                ReleaseConfiguration::class.java,
                ReleaseWiringCollaborators::class.java,
            )
        slice.run { context ->
            context.startupFailure.shouldBeNull()
            context.getBean(FamilyRegistry::class.java)[LAKE].shouldBeNull()
        }
        slice.withDeclaration(spi.declaration()).withGraph(graph) refusesWith "declared family missing provider: $key"
        slice.withDeclaration(spi.declaration()).withProvider(extension) refusesWith "declared family missing graph descriptor: $key"
        slice.withGraph(graph) refusesWith "is not a production family"
        slice.withProvider(extension) refusesWith "undeclared family provider: $key"
        slice.withExtension(spi).withBean("stray", FamilyDescriptor::class.java, ::strayDescriptor) refusesWith "is not a declared family"
        slice.withUserConfiguration(DuplicatePipeline::class.java) refusesWith "duplicate family registration: pipeline"
        slice.withExtension(spi).run { context ->
            context.startupFailure.shouldBeNull()
            context.getBean(FamilyRegistry::class.java)[key].shouldNotBeNull()
        }
    }

    private infix fun ApplicationContextRunner.refusesWith(message: String) {
        run { context ->
            generateSequence(context.startupFailure.shouldNotBeNull()) { it.cause }
                .joinToString(" | ") { it.message.orEmpty() } shouldContain message
        }
    }

    private fun strayDescriptor(): FamilyDescriptor<*> {
        val pipeline = DuplicatePipeline().secondPipelineFamily()
        return FamilyDescriptor(
            key = FamilyKey("stray_widget"),
            rootSelectors = pipeline.rootSelectors,
            capabilities = pipeline.capabilities,
            extractorSchemaVersion = pipeline.extractorSchemaVersion,
            provider = pipeline.provider,
            safeSummary = FamilyDescriptor.NO_SAFE_SUMMARY,
        )
    }

    /** [family] with a storage port that reads and cannot write. */
    private class ReadOnlyFamily<T : Any>(
        family: PromotableFamily<T>,
    ) : PromotableFamily<T> by family {
        override val storage: PromotableStoragePort<T> =
            object : PromotableStoragePort<T> by checkNotNull(family.storage) {
                override val isSaveCapable: Boolean = false
            }
    }

    @Configuration
    @Suppress("unused") // read by the context runner
    class DuplicatePipeline {
        @Bean
        fun secondPipelineFamily(): FamilyDescriptor<*> =
            ReleaseDependencyFamilies.descriptor(ReleaseFamily.PIPELINE, DependencySource { null }, StatementCeiling.NONE)
    }

    private companion object {
        val LAKE = FamilyKey("lake_table_definition")
        val PORTABLE =
            listOf(
                FamilyKey.TEMPLATE,
                FamilyKey.PARAMETER_SET,
                FamilyKey.PIPELINE,
                FamilyKey.VISUALIZATION,
                FamilyKey.DASHBOARD,
                FamilyKey.API_ENDPOINT,
                FamilyKey("shape"),
                FamilyKey("page"),
            )
    }
}
