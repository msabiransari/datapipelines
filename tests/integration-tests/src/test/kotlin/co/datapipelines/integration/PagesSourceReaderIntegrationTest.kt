package co.datapipelines.integration

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import java.nio.file.Path

/**
 * Full P6 (#1352) DP Pages bounded pipeline source reader, unrecorded nested execution,
 * sub-second script cancellation, V85 custodian certification, and cutover integration gate suite.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PagesSourceReaderIntegrationTest : SharedLocalAuthE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private lateinit var rig: PagesSourceTestRig
    private lateinit var certifiedDs: PagesSourceTestRig.DatasourceFact
    private lateinit var directoryPipe: PagesSourceTestRig.ReleasedPipelineInfo
    private lateinit var nestedParentPipe: PagesSourceTestRig.ReleasedPipelineInfo

    @BeforeAll
    fun setUpFixtures() {
        rig = PagesSourceTestRig(context, port)
        rig.initWorkspaceAndCustomerDb()

        // Release canonical shapes for Directory, LocalMoney, FixedMoney, and RowMoney tests.
        rig.saveAndReleaseShape(PagesSourceTestRig.STAFF_SUMMARY_SHAPE)
        rig.saveAndReleaseShape(PagesSourceTestRig.LOCAL_MONEY_SHAPE)
        rig.saveAndReleaseShape(PagesSourceTestRig.FIXED_MONEY_SHAPE)
        rig.saveAndReleaseShape(PagesSourceTestRig.ROW_CURRENCY_MONEY_SHAPE)

        certifiedDs = rig.registerDatasource("p6_staff_ro_pg")
        rig.certify(certifiedDs, "p6-primary-staff-cert")

        val dirSql =
            """
            SELECT staff_id, display_name, job_title, salary_amount, salary_currency
            FROM public.staff
            WHERE (CAST(:job AS text) IS NULL OR job_title = CAST(:job AS text))
            ORDER BY staff_id ASC
            OFFSET :start_row
            LIMIT :fetch_rows
            """.trimIndent()
        rig.createAndReleaseSqlTemplate("p6_dir_sql", dirSql)

        val dirParams =
            mapOf(
                "job" to mapOf("type" to "STRING", "required" to false),
                "start_row" to mapOf("type" to "INTEGER", "required" to true),
                "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
            )
        directoryPipe =
            rig.createAndReleasePipeline(
                name = "people/staff-directory",
                parameters = dirParams,
                nodes =
                    listOf(
                        mapOf(
                            "id" to "query_staff",
                            "type" to "DQL",
                            "source" to certifiedDs.name,
                            "template" to mapOf("id" to "p6_dir_sql", "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        nestedParentPipe =
            rig.createAndReleasePipeline(
                name = "people/staff-nested-parent",
                parameters = dirParams,
                nodes =
                    listOf(
                        mapOf(
                            "id" to "call_dir",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to directoryPipe.name, "version" to 1),
                            "parameters" to
                                mapOf(
                                    "job" to "\${job}",
                                    "start_row" to "\${start_row}",
                                    "fetch_rows" to "\${fetch_rows}",
                                ),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
    }

    @Test
    fun `stock boot A1 describe, zero-execution compile, nested write refusal, isolated SCRIPT target, paging and metadata outages`() =
        PagesSourceReaderScenarios.runStockBootDescribeAndOutages(rig, certifiedDs, directoryPipe, nestedParentPipe)

    @Test
    fun `six ReadOnlyPipelineRule callers preserve baseline compatibility while Pages refuses wrapper and lake`() =
        PagesSourceReaderScenarios.runSixCallerReadOnlyCompatibility(rig, certifiedDs, directoryPipe)

    @Test
    fun `B511 B514 B522 B539 Web-bound live reads, probe slices, shared-binding dedup, static zero, fragment single and live filter`() =
        PagesSourceReaderScenarios.runLiveReadsDedupAndFilter(rig, certifiedDs, directoryPipe, nestedParentPipe)

    @Test
    fun `B526 B527 multibyte exact-fit vs private and public byte limits, unpaged maxRows overflow, parallelBindings and queued expiry`() =
        PagesSourceReaderScenarios.runBudgetsUnpagedAndParallel(rig, certifiedDs, directoryPipe)

    @Test
    fun `B522-524 A2 single-command probe lifetime, confirmed-full 429, withheld vs unreadable 503, overlap shift, zero history-Redis writes and log redaction`() =
        PagesSourceProbeAndScriptScenarios.runA2ProbeLifecycleAdmissionAndZeroHistory(rig, certifiedDs, directoryPipe, nestedParentPipe)

    @Test
    fun `B524 post-admission SCRIPT pool exhaustion 429, sub-second real JS and JSONata cancellation with controlled clock, and JDBC outage`() =
        PagesSourceProbeAndScriptScenarios.runPostAdmissionScriptPoolSubSecondAndJdbcOutage(rig, certifiedDs, directoryPipe)

    @Test
    fun `B522-524 absent domestic currency local-money release, fixed-money control, empty-result currency sibling check and presentation fault`() =
        PagesSourceProbeAndScriptScenarios.runCurrencyAndPresentationFaults(rig, certifiedDs)

    @Test
    fun `V85 restricted custodian login custody, 42501 guards, 256-257 UTF-8 evidence_ref, issuer race, lost-reply retry, generation bump and shared-login record`() =
        PagesSourceCustodyAndCutoverScenarios.runRestrictedCustodianAndEvidenceRules(rig)

    @Test
    fun `credential_kind none read-only vs writable SQLite negative control and zero-register-lookup SCRIPT-only and empty-set controls`(
        @TempDir tempDir: Path,
    ) = PagesSourceCustodyAndCutoverScenarios.runPasswordlessSqliteAndDialectInvalidation(rig, certifiedDs, directoryPipe, tempDir)

    @Test
    fun `structured certification log deduplication across leases, authorized status and authorized sitemap`() =
        PagesSourceCustodyAndCutoverScenarios.runLogDeduplicationAcrossLeasesStatusAndSitemap(rig)

    @Test
    fun `widening drain rehearsal, scoped A3 lookup on two-page fixture and same-name replacement barrier`() =
        PagesSourceCustodyAndCutoverScenarios.runWideningDrainRestoreCutoverScopedLookupAndReplacement(rig, certifiedDs, directoryPipe)
}
