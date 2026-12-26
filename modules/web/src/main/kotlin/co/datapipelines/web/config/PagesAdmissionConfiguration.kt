package co.datapipelines.web.config

import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pipeline.AuthoringGuard
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/** The pre-migration inventory is provisional. No private Pages consumer can bypass this bean on normal boot. */
@Configuration(proxyBeanMethods = false)
class PagesAdmissionConfiguration {
    @Bean
    @org.springframework.context.annotation.DependsOn("designCompatibility")
    fun designBrowser(
        jdbc: NamedParameterJdbcTemplate,
        guard: AuthoringGuard,
    ): DesignBrowser = DesignBrowser(jdbc.jdbcOperations, guard.developmentPosture)

    @Bean
    @org.springframework.context.annotation.DependsOn("designCompatibility")
    fun designDraftInventory(jdbc: NamedParameterJdbcTemplate): DesignDraftInventory = DesignDraftInventory(jdbc.jdbcOperations)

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

/** Only after retained admission can the authoring-off check inspect ordinary working versions. */
class DesignDraftInventory(
    private val jdbc: JdbcOperations,
) {
    fun read(): Map<String, List<String>> =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    mapOf(
                        "page" to DesignInventory.draftNames(db, DesignKind.PAGE),
                        "shape" to DesignInventory.draftNames(db, DesignKind.SHAPE),
                    )
                },
            ),
        )
}
