package co.datapipelines.web.config

import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.lake.LakeReferenceScan
import co.datapipelines.application.lake.LakeReferenceScanService
import co.datapipelines.application.lake.LakeScanStatus
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.SelectorProbe
import co.datapipelines.pipeline.DatasourceRegistry
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.web.lake.LakeReferenceConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/**
 * The backfill's paging (slice D-C): the worklist is a live query, so the stand-in index answers from a mutable set the
 * stand-in scanner shrinks — exactly what a committed scan row does to `unscannedReleased`. A version that fails is
 * left in the set (no row is written), which is the property the termination rule must survive.
 */
class LakeReferenceBackfillTest {
    private val workspace = UUID.randomUUID()
    private val unscanned = LinkedHashSet<ScannedVersion>()
    private val failing = HashSet<ScannedVersion>()
    private val limits = mutableListOf<Int>()
    private val attempts = mutableListOf<ScannedVersion>()

    private val index =
        mockk<LakeReferenceIndexRepository>().also { index ->
            every { index.unscannedReleased(LakeReferenceScanService.SCANNER_VERSION, any()) } answers {
                val limit = secondArg<Int>()
                limits += limit
                unscanned.take(limit)
            }
        }
    private val scanner =
        mockk<LakeReferenceScanService>().also { scanner ->
            every { scanner.scan(any()) } answers {
                val version = firstArg<ScannedVersion>()
                attempts += version
                check(version !in failing) { "planted scan failure" }
                unscanned -= version
                LakeReferenceScan(version, "n", LakeScanStatus.EXACT, emptyList(), LakeReferenceScanService.SCANNER_VERSION, emptyList())
            }
        }

    private fun backfill(pageSize: Int) = LakeReferenceBackfill(index, scanner, TransactionOperations.withoutTransaction(), pageSize)

    private fun released(count: Int): List<ScannedVersion> =
        (1..count).map { ScannedVersion(workspace, ReleaseFamily.PIPELINE, UUID.randomUUID(), 1) }.also { unscanned += it }

    @Test
    fun `every page is drained, and a second pass finds nothing`() {
        released(25)
        backfill(pageSize = 10).backfill() shouldBe LakeReferenceBackfill.Outcome(scanned = 25, failed = 0)
        unscanned.size shouldBe 0
        backfill(pageSize = 10).backfill() shouldBe LakeReferenceBackfill.Outcome(scanned = 0, failed = 0)
    }

    @Test
    fun `a version that fails every time is tried once, and does not hide the versions behind it`() {
        val versions = released(25)
        failing += versions[0]
        failing += versions[9]

        backfill(pageSize = 10).backfill() shouldBe LakeReferenceBackfill.Outcome(scanned = 23, failed = 2)
        attempts.size shouldBe 25
        unscanned shouldBe setOf(versions[0], versions[9])
    }

    @Test
    fun `a page with no successful scan ends the pass - a worklist of failures cannot spin it`() {
        failing += released(30)

        backfill(pageSize = 10).backfill() shouldBe LakeReferenceBackfill.Outcome(scanned = 0, failed = 10)
        attempts.size shouldBe 10
    }

    @ParameterizedTest
    @CsvSource("false,,100", "false,1,1", "false,1000,1000", "true,,100", "true,1,1", "true,1000,1000")
    fun `the boot query uses the bound page size or its default`(
        managed: Boolean,
        configured: Int?,
        expected: Int,
    ) {
        bootContext(managed, configured).run { context ->
            context.startupFailure shouldBe null
            limits shouldBe listOf(expected)
            context.getBeansOfType(LakeReferenceBackfill::class.java).keys shouldBe setOf("lakeReferenceBackfill")
        }
    }

    @ParameterizedTest
    @CsvSource("false,0", "false,1001", "true,0", "true,1001")
    fun `out of range page sizes refuse boot before the backfill query`(
        managed: Boolean,
        configured: Int,
    ) {
        bootContext(managed, configured).run { context ->
            val failure =
                requireNotNull(context.startupFailure) { "Expected $PAGE_SIZE_KEY=$configured to reject boot" }
            generateSequence(failure) { it.cause }.last().message shouldContain "$PAGE_SIZE_KEY must be 1..1000, was $configured"
            limits shouldBe emptyList()
            attempts shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `boot skips a failed first row and drains the later work`(managed: Boolean) {
        val versions = released(5)
        val failed = versions.first()
        failing += failed
        bootContext(managed, configured = 3).run { context ->
            context.startupFailure shouldBe null
            limits shouldBe listOf(3, 4, 4)
            attempts shouldBe versions
            unscanned shouldBe setOf(failed)
        }
    }

    private fun bootContext(
        managed: Boolean,
        configured: Int?,
    ): ApplicationContextRunner =
        ApplicationContextRunner()
            .withUserConfiguration(LakeReferenceConfiguration::class.java)
            .withBean("fixtureIndex", LakeReferenceIndexRepository::class.java, { index }, { it.isPrimary = true })
            .withBean("fixtureScanner", LakeReferenceScanService::class.java, { scanner }, { it.isPrimary = true })
            .withBean(PlatformTransactionManager::class.java, {
                mockk(relaxed = true) {
                    every { getTransaction(any()) } answers { SimpleTransactionStatus() }
                }
            })
            .withBean(NamedParameterJdbcTemplate::class.java, { mockk() })
            .withBean(PipelineRepository::class.java, { mockk() })
            .withBean(TemplateRepository::class.java, { mockk() })
            .withBean(WorkspaceTemplateEngines::class.java, { mockk() })
            .withBean(ParameterSetRepository::class.java, { mockk() })
            .withBean(SelectorProbe::class.java, { mockk() })
            .withBean("contractDatasourceRegistry", DatasourceRegistry::class.java, { mockk() })
            .withBean(co.datapipelines.datasources.DatasourceRegistry::class.java, { mockk() })
            .withBean(LakeTableCatalog::class.java, { mockk() })
            .withBean(OrgContext::class.java, { mockk() })
            .withPropertyValues("datapipelines.lake.enabled=$managed")
            .let { runner -> if (configured == null) runner else runner.withPropertyValues("$PAGE_SIZE_KEY=$configured") }

    private companion object {
        const val PAGE_SIZE_KEY = "datapipelines.release.dependencies.lake-reference-backfill-page-size"
    }
}
