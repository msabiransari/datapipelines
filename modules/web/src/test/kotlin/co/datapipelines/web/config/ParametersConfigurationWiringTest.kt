package co.datapipelines.web.config

import co.datapipelines.parameters.ParameterEvaluator
import co.datapipelines.parameters.ParameterSetService
import co.datapipelines.parameters.ParameterSetValidator
import co.datapipelines.parameters.ParametersConfig
import co.datapipelines.parameters.ParametersProperties
import co.datapipelines.parameters.SelectorPool
import co.datapipelines.parameters.SelectorRunner
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/**
 * The parameter engine's surface graph (record §2.4, lane D's A.1): `ParametersConfiguration`
 * builds the runner, the evaluator and the ONE `SelectorPool` from one `ParametersConfig`
 * (C27 — three constructions from one config is what keeps the statement-level and
 * evaluate-level limits from disagreeing), every frozen collaborator resolves, and the
 * `datapipelines.parameters.selectors.abandoned` gauge scrapes a REAL pool over a REAL registry (the
 * 194c pass, observation 4: the scrape is also the dead-thread prune's only caller — a
 * strict mock would make a missing call unobservable, so the pool here is real).
 */
class ParametersConfigurationWiringTest {
    private val context =
        ApplicationContextRunner()
            .withUserConfiguration(ParametersConfiguration::class.java, Collaborators::class.java)

    @Test
    fun `the whole graph builds - service, validator, runner, evaluator and the one pool`() {
        context.run { context ->
            context.getBean(ParameterSetService::class.java) shouldNotBe null
            context.getBean(ParameterSetValidator::class.java) shouldNotBe null
            context.getBean(SelectorRunner::class.java) shouldNotBe null
            context.getBean(ParameterEvaluator::class.java) shouldNotBe null
            context.getBean(SelectorPool::class.java) shouldNotBe null
            val pool = context.getBean(SelectorPool::class.java)
            pool.size shouldBe context.getBean(ParametersConfig::class.java).maxConcurrentSelectorQueries
        }
    }

    @Test
    fun `the bound properties reach the domain config, bounds enforced at construction`() {
        context.run { context ->
            val config = context.getBean(ParametersConfig::class.java)
            config.maxParametersPerSet shouldBe 64
            config.maxConcurrentSelectorQueries shouldBe 4
            config.maxWaitingSelectorQueries shouldBe 64
        }
    }

    @Test
    fun `a property override binds through ParametersProperties into the shared config and the pool's size`() {
        val properties =
            mapOf(
                "datapipelines.parameters.max-concurrent-selector-queries" to "2",
                "datapipelines.parameters.max-waiting-selector-queries" to "8",
            )
        val source = MapConfigurationPropertySource(properties)
        val bound =
            Binder(source).bind("datapipelines.parameters", Bindable.of(ParametersProperties::class.java)).get().toConfig()
        bound.maxConcurrentSelectorQueries shouldBe 2
        SelectorPool(bound).size shouldBe 2
        SelectorPool(bound).queue shouldBe 10
    }

    /** The gauge over a REAL pool + REAL registry (MISTAKES: a strict mock hides the missing call). */
    @Test
    fun `the gauge reads the pool's abandoned adder and the scrape prunes dead worker threads`() {
        val pool = SelectorPool(ParametersConfig())
        val configuration = ParametersConfiguration()
        val meters = SimpleMeterRegistry()
        configuration.parametersSelectorsAbandonedGauge(pool, meters)

        pool.abandoned.increment()
        val gauge = meters.get("datapipelines.parameters.selectors.abandoned").gauge()
        gauge.value() shouldBe 1.0

        // Observation 4 (194c security pass): the scrape is the prune's caller. Plant a DEAD
        // worker Thread in the pool's abandoned set the way a real abandonment leaves it, read
        // the gauge (Micrometer's scrape), and the dead entry must be gone.
        val field = SelectorPool::class.java.getDeclaredField("abandonedThreads")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val threads = field.get(pool) as MutableSet<Thread>
        val dead =
            Thread({}, "selector-dead-test").apply {
                start()
                join()
            }
        threads.add(dead)
        gauge.value() shouldBe 1.0
        threads.none { it === dead } shouldBe true
    }

    /** The frozen collaborators the graph needs, as beans a test context can resolve. */
    @Configuration
    @Suppress("unused")
    class Collaborators {
        /** #517 — the workspace writer guard the services now require; the graph, not the lock, is under test here. */
        @Bean
        fun releaseMutationGuard(): co.datapipelines.pipeline.release.ReleaseMutationGuard =
            co.datapipelines.pipeline.release.ReleaseMutationGuard.NONE

        /** #873 §D — the transitive restore recheck the restores now take; the graph, not the walk, is under test here. */
        @Bean
        fun restoreDependencyGuard(): co.datapipelines.pipeline.release.RestoreDependencyGuard =
            co.datapipelines.pipeline.release.RestoreDependencyGuard.DIRECT_ONLY

        /** #517 round three — the bound a restore refusal's blockers list truncates at; the shipped default. */
        @Bean
        fun releaseBounds(): co.datapipelines.pipeline.release.ReleaseBounds =
            co.datapipelines.pipeline.release
                .ReleaseBounds()

        /** #778 — the lake reference scanner's release seam; the graph, not the index, is under test here. */
        @Bean
        fun releasedVersionObserver(): co.datapipelines.pipeline.release.ReleasedVersionObserver =
            co.datapipelines.pipeline.release.ReleasedVersionObserver.NONE

        private fun dataSource(): javax.sql.DataSource = io.mockk.mockk(relaxed = true)

        @Bean
        fun jdbcTemplate(): NamedParameterJdbcTemplate = NamedParameterJdbcTemplate(dataSource())

        @Bean
        fun templateEngines(): co.datapipelines.templates.WorkspaceTemplateEngines =
            co.datapipelines.templates.WorkspaceTemplateEngines(
                co.datapipelines.templates.TemplateRepository(NamedParameterJdbcTemplate(dataSource())),
                cacheSize = 64,
                renderTimeoutMs = 5_000,
                maxOutputChars = 1_000_000,
            )

        /** #320 — the dashboards that pin a set release; the graph test builds the service, it never purges. */
        @Bean
        fun parameterSetConsumers(): co.datapipelines.parameters.ParameterSetConsumers = io.mockk.mockk(relaxed = true)

        @Bean
        fun templateRepository(): co.datapipelines.templates.TemplateRepository =
            co.datapipelines.templates.TemplateRepository(NamedParameterJdbcTemplate(dataSource()))

        @Bean
        fun templateDryRenderer(
            engines: co.datapipelines.templates.WorkspaceTemplateEngines,
        ): co.datapipelines.pipeline.TemplateDryRenderer = co.datapipelines.templates.TemplateDryRendererImpl(engines)

        @Bean
        fun datasources(): co.datapipelines.datasources.DatasourceRegistry = io.mockk.mockk(relaxed = true)

        @Bean
        fun contractDatasources(): co.datapipelines.pipeline.DatasourceRegistry = io.mockk.mockk(relaxed = true)

        /** #1135 r5 F3: the REST import's bundle check judges batch payloads with the production template validator. */
        @Bean
        fun templateValidator(): co.datapipelines.templates.TemplateValidator = io.mockk.mockk(relaxed = true)

        @Bean
        fun authoringGuard(): co.datapipelines.pipeline.AuthoringGuard = co.datapipelines.pipeline.AuthoringGuard(true)

        @Bean
        fun orgContext(): co.datapipelines.pipeline.OrgContext = co.datapipelines.pipeline.OrgContext.DEFAULTS

        @Bean
        fun transactionManager(): org.springframework.transaction.PlatformTransactionManager = io.mockk.mockk(relaxed = true)

        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()

        @Bean
        fun templateImportService(): co.datapipelines.web.templates.TemplateImportService = io.mockk.mockk(relaxed = true)

        // The lensed status read the validator and the service take — the production bean is
        // PipelineLifecycleConfiguration's; the slice provides the same shape here.
        @Bean
        fun templateVersionStatuses(): co.datapipelines.pipeline.TemplateVersionStatuses =
            co.datapipelines.pipeline.TemplateVersionStatuses { _, _, _ -> null }

        // #737 — the restore recheck's entity question the validator takes; the production bean is
        // PipelineLifecycleConfiguration's `templateIds`.
        @Bean
        fun templateIds(): co.datapipelines.pipeline.TemplateIds = co.datapipelines.pipeline.TemplateIds { _, _ -> false }

        @Bean
        fun templateReleaser(): co.datapipelines.pipeline.TemplateReleaser =
            co.datapipelines.pipeline.TemplateReleaser { _, _, _, _ -> error("not reached in a wiring test") }
    }
}
