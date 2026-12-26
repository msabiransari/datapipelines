package co.datapipelines.web.config

import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.application.promotion.PageDependencyProvider
import co.datapipelines.application.promotion.ShapeDependencyProvider
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.SelectorKind
import co.datapipelines.pages.DesignKind
import co.datapipelines.pipeline.PipelineRepository
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/** Register each rank once and keep the plan's bounded readers independent of the transfer writer. */
@Configuration
class DesignFamilyConfiguration(
    private val jdbc: NamedParameterJdbcTemplate,
    private val pipelines: PipelineRepository,
    private val commands: DesignCommands,
    private val writer: DesignWriter,
    private val compatibility: DesignCompatibility,
) {
    @Bean
    fun pagePromotableFamily(): PromotableFamily<*> = provider(BuiltInPromotableFamilies.PAGE, DesignKind.PAGE)

    @Bean
    fun shapePromotableFamily(): PromotableFamily<*> = provider(BuiltInPromotableFamilies.SHAPE, DesignKind.SHAPE)

    @Bean
    fun pageDependencyFamily(ceiling: PostgresStatementCeiling): FamilyDescriptor<*> =
        FamilyDescriptor(
            key = FamilyKey("page"),
            rootSelectors = setOf(SelectorKind.EXACT_VERSION),
            capabilities = BuiltInPromotableFamilies.PAGE.capabilities,
            extractorSchemaVersion = 1,
            provider = PageDependencyProvider(ceiling),
            safeSummary = FamilyDescriptor.NO_SAFE_SUMMARY,
        )

    @Bean
    fun shapeDependencyFamily(ceiling: PostgresStatementCeiling): FamilyDescriptor<*> =
        FamilyDescriptor(
            key = FamilyKey("shape"),
            rootSelectors = setOf(SelectorKind.EXACT_VERSION),
            capabilities = BuiltInPromotableFamilies.SHAPE.capabilities,
            extractorSchemaVersion = 1,
            provider = ShapeDependencyProvider(ceiling),
            safeSummary = FamilyDescriptor.NO_SAFE_SUMMARY,
        )

    private fun provider(
        family: PromotableFamilyDescriptor,
        kind: DesignKind,
    ): DesignPromotableFamily {
        val storage = DesignTransferStorage(kind, jdbc.jdbcOperations, commands, writer, compatibility)
        return DesignPromotableFamily(family, storage.port, pipelines)
    }
}
