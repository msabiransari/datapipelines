package co.datapipelines.web.release

import co.datapipelines.application.endpoints.EndpointReleaseSteps
import co.datapipelines.application.lake.LakeReferenceScanService
import co.datapipelines.pipeline.PipelineReleaseService
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.web.templates.TemplateReleaseService
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.mockk
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

/**
 * The collaborators `ReleaseConfiguration`'s graph needs, as beans a test context resolves: the wiring, not the
 * persistence, is under test (the integration suite runs the same beans against PostgreSQL).
 */
@Configuration
@Suppress("unused") // read by the context runner, never called
class ReleaseWiringCollaborators {
    @Bean
    fun jdbcTemplate(): NamedParameterJdbcTemplate = NamedParameterJdbcTemplate(mockk<javax.sql.DataSource>(relaxed = true))

    @Bean
    fun objectMapper(): ObjectMapper = ObjectMapper()

    @Bean
    fun pipelineReleaseService(): PipelineReleaseService = mockk(relaxed = true)

    @Bean
    fun pipelineRepository(): PipelineRepository = mockk(relaxed = true)

    @Bean
    fun templateRepository(): TemplateRepository = mockk(relaxed = true)

    @Bean
    fun templateReleaseService(): TemplateReleaseService = mockk(relaxed = true)

    /** #873 §B — the three family services the coordinator's new participants release through. */
    @Bean
    fun parameterSetService(): co.datapipelines.parameters.ParameterSetService = mockk(relaxed = true)

    @Bean
    fun visualizationService(): co.datapipelines.visualization.VisualizationService = mockk(relaxed = true)

    @Bean
    fun dashboardService(): co.datapipelines.visualization.DashboardService = mockk(relaxed = true)

    @Bean
    fun metadataTransactionManager(): PlatformTransactionManager = mockk(relaxed = true)

    /** The scanner, under its own type as production declares it: the release observer, and the promotion receiver's (#1291). */
    @Bean
    fun releasedVersionObserver(): LakeReferenceScanService = mockk(relaxed = true)

    /** #786 — the API family's release steps, the coordinator's second root. */
    @Bean
    fun endpointReleaseSteps(): EndpointReleaseSteps = mockk(relaxed = true)
}
