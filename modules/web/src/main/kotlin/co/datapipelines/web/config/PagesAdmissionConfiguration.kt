package co.datapipelines.web.config

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/** The pre-migration inventory is provisional. No private Pages consumer can bypass this bean on normal boot. */
@Configuration(proxyBeanMethods = false)
class PagesAdmissionConfiguration {
    @Bean
    @DependsOnDatabaseInitialization
    fun designCompatibility(
        startup: PagesStartup,
        jdbc: NamedParameterJdbcTemplate,
        staged: PromotionStagedVersionRepository,
    ): DesignCompatibility {
        check(!startup.enrolled) { "DP_PAGES_ADMISSION_MODE enrolled requires the unavailable participant verifier." }
        val admission = DesignCompatibility(startup.verified())
        admission.verifyRetained(jdbc.jdbcOperations, staged)
        return admission
    }
}
