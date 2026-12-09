package co.datapipelines.web.dashboards

import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.parameters.ParametersConfig
import co.datapipelines.parameters.SelectorPool
import co.datapipelines.parameters.SelectorRunner
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.web.templates.TemplateImportService
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
internal class LookupConfiguration {
    @Bean
    @Suppress("LongParameterList") // the collaborators are the existing metadata, template and selector ports
    fun lookupQueries(
        templates: TemplateRepository,
        imports: TemplateImportService,
        validator: TemplateValidator,
        engines: WorkspaceTemplateEngines,
        datasources: DatasourceRepository,
        runner: SelectorRunner,
        pool: SelectorPool,
        config: ParametersConfig,
    ): LookupQueries = LookupQueries(LookupTemplates(templates, imports, validator), engines, datasources, runner, pool, config)
}
