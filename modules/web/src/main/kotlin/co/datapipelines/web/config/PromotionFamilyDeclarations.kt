package co.datapipelines.web.config

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.dependencies.LocalOnlyPromotableFamily
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The eight System families this server declares (#1290 P01a A1), one bean each, and the two providers that hold nothing to
 * transfer (`schedule` and `datasource`, `LOCAL_ONLY`). A declaration says what a family IS; its provider
 * ([PromotionFamilyConfiguration]) and its dependency-graph descriptor are separate beans, and the registry refuses startup
 * unless the three agree one to one. An extension adds its own three beans the same way.
 */
@Configuration
class PromotionFamilyDeclarations {
    @Bean
    fun shapeFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.SHAPE

    @Bean
    fun pageFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.PAGE

    @Bean
    fun templateFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.TEMPLATE

    @Bean
    fun parameterSetFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.PARAMETER_SET

    @Bean
    fun pipelineFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.PIPELINE

    @Bean
    fun visualizationFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.VISUALIZATION

    @Bean
    fun dashboardFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.DASHBOARD

    @Bean
    fun endpointFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.API_ENDPOINT

    @Bean
    fun scheduleFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.SCHEDULE

    @Bean
    fun datasourceFamilyDeclaration(): PromotableFamilyDescriptor = BuiltInPromotableFamilies.DATASOURCE

    @Bean
    fun schedulePromotableFamily(): PromotableFamily<*> = LocalOnlyPromotableFamily(BuiltInPromotableFamilies.SCHEDULE)

    @Bean
    fun datasourcePromotableFamily(): PromotableFamily<*> = LocalOnlyPromotableFamily(BuiltInPromotableFamilies.DATASOURCE)
}
