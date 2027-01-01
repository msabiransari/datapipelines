package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.integration.PagesHostDispatchBudgetSupport.BudgetHttpFixture
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewMintResult
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.web.config.PagesHostDispatchConfiguration
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcOperations
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * Real Tomcat HTTP/1.1 + real PostgreSQL content-store + real Redis 7 preview handoff budget/deadline
 * verifier for `PagesHostDispatchIntegrationTest` (`1353-r4.1`). Loads `content-store/v1/install.sql`
 * directly from `-Ddp.pagesStore.distDir` with zero repository-root walking.
 */
private const val CUSTOMER_HOST = "budget.pages1353.test"
private const val PREVIEW_HOST = "preview.pages1353.test"
private const val FIT_ALPHA = "FitAlphaRow12345"
private const val FIT_BETA_1 = "FitBetaRow123456"
private const val FIT_BETA_2 = "FitBetaLook12345"

internal object PagesHostDispatchBudgetSupport {
    private const val PLATFORM_HOST = "platform.pages1353.test"
    private const val OVER_BETA_2 = "FitBetaLook12345X"

    data class BudgetHttpFixture(
        val port: Int,
        val recordService: RecordService,
        val overPageId: UUID,
        val fitScope: String,
        val overScope: String,
        val fitCookie: String,
        val overCookie: String,
        val fp: String,
        val mixed: Map<String, Pair<String, String>>,
    )

    @Suppress("LongMethod", "LongParameterList")
    fun verifyHttpCustomerAndPreviewBudgetAndDeadline(
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        handoffPwFile: Path,
        recoveryFile: Path,
        installationId: UUID,
    ) {
        val shortTag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val tempDir = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir")).resolve("r$shortTag")).toRealPath()
        val suffix = "r41_$shortTag"
        val budgetDb = "dp_$suffix"
        val budgetJdbcUrl = "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/$budgetDb"
        val schema = "cs_$suffix"
        val migRole = "dp_mig_$suffix"
        val rdrRole = "dp_rdr_$suffix"
        val wtrRole = "dp_wtr_$suffix"
        val workspaceId = UUID.randomUUID()
        val siteId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()

        val rowFitA = EditorialValidation.canonicalRowBytes(mapOf("title" to PagesValue.Text(FIT_ALPHA)))
        val rowFitB1 = EditorialValidation.canonicalRowBytes(mapOf("title" to PagesValue.Text(FIT_BETA_1)))
        val rowFitB2 = EditorialValidation.canonicalRowBytes(mapOf("title" to PagesValue.Text(FIT_BETA_2)))
        val exactBudget = rowFitA + rowFitB1 + rowFitB2
        (EditorialValidation.canonicalRowBytes(mapOf("title" to PagesValue.Text(OVER_BETA_2))) - rowFitB2) shouldBe 1L

        var appContext: ServletWebServerApplicationContext? = null
        var witnessWriter: AutoCloseable? = null
        try {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                conn.createStatement().use { it.execute("""CREATE DATABASE "$budgetDb"""") }
            }
            val distDir =
                Path.of(requireNotNull(System.getProperty("dp.pagesStore.distDir")) { "dp.pagesStore.distDir not set" })
            val rawSql = Files.readString(distDir.resolve("share/content-store/v1/install.sql"), Charsets.UTF_8)
            PagesHostDispatchBudgetSeeding.provisionContentStoreSchema(
                postgres,
                budgetDb,
                budgetJdbcUrl,
                rawSql,
                schema,
                migRole,
                rdrRole,
                wtrRole,
                workspaceId,
                bindingId,
            )

            val witnessDir = Files.createDirectories(tempDir.resolve("w"))
            val custodyDir = Files.createDirectories(tempDir.resolve("c"))
            val enrollFile = custodyDir.resolve("enrollment.json")
            val fleetFile = tempDir.resolve("fleet.json")
            val ingressFile = tempDir.resolve("pages-ingress.json")
            val fleetBytes = Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)!!.use { it.readBytes() }
            Files.write(fleetFile, fleetBytes)
            val fleetSha = PagesHostDispatchBudgetSeeding.sha256Hex(fleetBytes)

            val sysId = PagesHostDispatchBudgetSeeding.querySystemIdentifier(postgres)
            val tuple =
                BindingTuple(
                    installationId,
                    workspaceId,
                    bindingId,
                    PhysicalTarget(WitnessLocation.Postgres(postgres.host, postgres.firstMappedPort, budgetDb, schema), sysId),
                )
            val (witnessTargetJson, startedWriter) =
                PagesHostDispatchBudgetSeeding.provisionEnrolledWitness(installationId, witnessDir, enrollFile, tuple)
            witnessWriter = startedWriter
            writeIngressFile(ingressFile, installationId, workspaceId, siteId)

            val logins = mapOf("r1" to StoreLogin(rdrRole, "p".toCharArray()), "w1" to StoreLogin(wtrRole, "p".toCharArray()))
            appContext =
                bootEnrolledMixedApp(
                    postgres = postgres,
                    jdbcUrl = budgetJdbcUrl,
                    redis = redis,
                    installationId = installationId,
                    witnessTargetJson = witnessTargetJson,
                    enrollFile = enrollFile,
                    fleetFile = fleetFile,
                    fleetSha = fleetSha,
                    ingressFile = ingressFile,
                    handoffPwFile = handoffPwFile,
                    recoveryFile = recoveryFile,
                    maxProjectedBytes = exactBudget,
                    deadlineMs = 600L,
                    logins = logins,
                )
            val fixture =
                seedHttpFixture(appContext, fleetBytes, installationId, workspaceId, siteId, bindingId, postgres, budgetDb, schema)
            assertExactFitAndOverflow(fixture)
            assertFragmentIsolation(fixture)
            assertPostgresLockTimeoutAndRecovery(fixture, postgres, budgetJdbcUrl, schema)
            HttpMixedChecks.assertMixedControls(fixture, postgres, budgetJdbcUrl, schema)
        } finally {
            runCatching { appContext?.close() }
            runCatching { witnessWriter?.close() }
            runCatching {
                DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                    conn.createStatement().use { st ->
                        runCatching { st.execute("""DROP DATABASE IF EXISTS "$budgetDb" WITH (FORCE)""") }
                        runCatching { st.execute("""DROP DATABASE IF EXISTS "${budgetDb}_items" WITH (FORCE)""") }
                        listOf(rdrRole, wtrRole, migRole).forEach { r ->
                            runCatching { st.execute("""DROP ROLE IF EXISTS "$r"""") }
                        }
                    }
                }
            }
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    private fun writeIngressFile(
        ingressFile: Path,
        installationId: UUID,
        workspaceId: UUID,
        siteId: UUID,
    ) {
        val ingressConfig =
            PagesIngressCodec.create(
                installationId = installationId,
                generation = 1L,
                platformOrigin = NormalizedOrigin.parse("https://$PLATFORM_HOST"),
                previewOrigin = NormalizedOrigin.parse("https://$PREVIEW_HOST"),
                customerOrigins = listOf(CustomerOriginEntry(workspaceId, siteId, NormalizedOrigin.parse("https://$CUSTOMER_HOST"))),
                listeners =
                    listOf(
                        IngressListener("probe", IngressListener.ListenerRole.PROBE, "127.0.0.1", 8080, listOf("127.0.0.1/32")),
                        IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("127.0.0.1/32")),
                    ),
            )
        Files.write(ingressFile, PagesIngressCodec.encode(ingressConfig))
    }

    @Suppress("LongParameterList")
    private fun seedHttpFixture(
        appContext: ServletWebServerApplicationContext,
        fleetBytes: ByteArray,
        installationId: UUID,
        workspaceId: UUID,
        siteId: UUID,
        bindingId: UUID,
        postgres: PostgreSQLContainer,
        budgetDb: String,
        schema: String,
    ): BudgetHttpFixture {
        val port = requireNotNull(appContext.webServer).port
        val jdbc = appContext.getBean(JdbcOperations::class.java)
        val dataSource = appContext.getBean(DataSource::class.java)
        val compilation = appContext.getBean(DesignCompilation::class.java)
        val designWriter = appContext.getBean(DesignWriter::class.java)
        val stores = requireNotNull(appContext.getBean(DesignCompatibility::class.java).contentStores) { "contentStores not wired" }
        val editorial = appContext.getBean(EditorialRecordService::class.java)
        val recordService = appContext.getBean(RecordService::class.java)
        val handoffPort = appContext.getBean(PreviewHandoffPort::class.java)
        val fingerprint = appContext.getBean(PagesPresentationFingerprint::class.java)
        val orgContext = appContext.getBean(OrgContext::class.java)
        val supported = PagesCapabilities.verifyBuild(fleetBytes)

        PagesHostDispatchBudgetSeeding.seedWorkspaceSiteAndStore(
            jdbc,
            designWriter,
            stores,
            supported,
            workspaceId,
            siteId,
            bindingId,
            postgres,
            budgetDb,
            schema,
            CUSTOMER_HOST,
        )
        val shapePin = PagesHostDispatchBudgetSeeding.seedShapeAndGrants(dataSource, jdbc, compilation, workspaceId, siteId, bindingId)
        publishBudgetRecords(editorial, workspaceId, siteId, shapePin)

        val mixed = seedMixed(appContext, postgres, budgetDb, workspaceId, siteId, shapePin, installationId)
        val (fitPageId, fitDigest) =
            seedBudgetPage(dataSource, jdbc, compilation, workspaceId, siteId, "FitTwoRecs", "/fit-two", "beta-fit")
        val (overPageId, overDigest) =
            seedBudgetPage(dataSource, jdbc, compilation, workspaceId, siteId, "OverTwoRecs", "/over-two", "beta-over")
        val fitCookie = exchangePreviewCookieOverHttp(port, handoffPort, installationId, workspaceId, siteId, fitPageId, fitDigest)
        val overCookie = exchangePreviewCookieOverHttp(port, handoffPort, installationId, workspaceId, siteId, overPageId, overDigest)
        val fp = fingerprint.fingerprint(PagesPresentations.productionDefault(orgContext.values[OrgContext.CURRENCY_CODE] as? String))
        return BudgetHttpFixture(
            port = port,
            recordService = recordService,
            overPageId = overPageId,
            fitScope = "/preview/$fitPageId/$fitDigest",
            overScope = "/preview/$overPageId/$overDigest",
            fitCookie = fitCookie,
            overCookie = overCookie,
            fp = fp,
            mixed = mixed,
        )
    }

    @Suppress("LongParameterList")
    private fun seedMixed(
        context: ServletWebServerApplicationContext,
        postgres: PostgreSQLContainer,
        budgetDb: String,
        workspaceId: UUID,
        siteId: UUID,
        shapePin: co.datapipelines.pages.RecordShapePin,
        installationId: UUID,
    ): Map<String, Pair<String, String>> {
        val port = requireNotNull(context.webServer).port
        val jdbc = context.getBean(JdbcOperations::class.java)
        val dataSource = context.getBean(DataSource::class.java)
        val compilation = context.getBean(DesignCompilation::class.java)
        val editorial = context.getBean(EditorialRecordService::class.java)
        val handoffPort = context.getBean(PreviewHandoffPort::class.java)
        HttpBudgetSource.createTable(postgres, budgetDb, FIT_ALPHA)
        HttpBudgetSource.seedMixedSource(
            context,
            jdbc,
            workspaceId,
            siteId,
            shapePin.shapeId,
            postgres,
            "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/${budgetDb}_items",
        )

        val mixed = linkedMapOf<String, Pair<String, String>>()

        fun register(
            path: String,
            type: String,
            pipelineFirst: Boolean,
        ) {
            val (id, digest) =
                PagesHostDispatchBudgetSeeding.seedTwoRecPage(
                    dataSource,
                    jdbc,
                    compilation,
                    workspaceId,
                    siteId,
                    "Mixed" + path.drop(1).replace("-", ""),
                    path,
                    type,
                    pipelineFirst,
                )
            val cookie = exchangePreviewCookieOverHttp(port, handoffPort, installationId, workspaceId, siteId, id, digest)
            mixed[path] = "/preview/$id/$digest" to cookie
        }
        register("/pipe-fit", "beta-fit", true)
        register("/pipe-over", "beta-over", true)
        register("/rec-fit", "alpha", false)
        register("/rec-over", "alpha-over", false)
        for (failure in listOf("bytes", "rows")) {
            for (over in listOf(false, true)) {
                val route = "/optional-" + failure + if (over) "-over" else "-fit"
                val type = "prefix-" + failure + if (over) "-over" else "-fit"
                val title = FIT_ALPHA + if (over) "X" else ""
                PagesHostDispatchBudgetSeeding.publishRecord(editorial, workspaceId, siteId, shapePin, type, "p-1", title)
                val later = if (failure == "bytes") "X".repeat(512) else "InvalidSecond"
                PagesHostDispatchBudgetSeeding.publishRecord(editorial, workspaceId, siteId, shapePin, type, "p-2", later)
                register(route, type, false)
            }
        }
        return mixed
    }

    private fun publishBudgetRecords(
        editorial: EditorialRecordService,
        workspaceId: UUID,
        siteId: UUID,
        shapePin: co.datapipelines.pages.RecordShapePin,
    ) {
        PagesHostDispatchBudgetSeeding.publishRecord(editorial, workspaceId, siteId, shapePin, "alpha", "a-1", FIT_ALPHA)
        PagesHostDispatchBudgetSeeding.publishRecord(editorial, workspaceId, siteId, shapePin, "alpha-over", "a-2", FIT_ALPHA + "X")
        PagesHostDispatchBudgetSeeding.publishRecord(editorial, workspaceId, siteId, shapePin, "beta-fit", "b-1", FIT_BETA_1)
        PagesHostDispatchBudgetSeeding.publishRecord(editorial, workspaceId, siteId, shapePin, "beta-fit", "b-2", FIT_BETA_2)
        PagesHostDispatchBudgetSeeding.publishRecord(editorial, workspaceId, siteId, shapePin, "beta-over", "o-1", FIT_BETA_1)
        PagesHostDispatchBudgetSeeding.publishRecord(editorial, workspaceId, siteId, shapePin, "beta-over", "o-2", OVER_BETA_2)
    }

    @Suppress("LongParameterList")
    private fun seedBudgetPage(
        dataSource: DataSource,
        jdbc: JdbcOperations,
        compilation: DesignCompilation,
        workspaceId: UUID,
        siteId: UUID,
        name: String,
        route: String,
        secondRecordType: String,
    ): Pair<UUID, String> =
        PagesHostDispatchBudgetSeeding.seedTwoRecPage(dataSource, jdbc, compilation, workspaceId, siteId, name, route, secondRecordType)

    private fun assertExactFitAndOverflow(f: BudgetHttpFixture) {
        val fitCust = PagesHostDispatchTestSupport.rawHttp(f.port, "GET", "/fit-two", CUSTOMER_HOST)
        fitCust.status shouldBe 200
        fitCust.body shouldContain FIT_ALPHA
        fitCust.body shouldContain FIT_BETA_1
        val fitPrev =
            PagesHostDispatchTestSupport.rawHttp(f.port, "GET", f.fitScope, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to f.fitCookie))
        fitPrev.status shouldBe 200
        fitPrev.body shouldContain FIT_BETA_1

        val overCust = PagesHostDispatchTestSupport.rawHttp(f.port, "GET", "/over-two", CUSTOMER_HOST)
        overCust.status shouldBe 413
        overCust.body shouldNotContain FIT_ALPHA
        overCust.body shouldNotContain FIT_BETA_1
        overCust.body shouldNotContain "max-projected-bytes"

        val overPrev =
            PagesHostDispatchTestSupport.rawHttp(f.port, "GET", f.overScope, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to f.overCookie))
        overPrev.status shouldBe 413
        overPrev.body shouldContain "max-projected-bytes"
        overPrev.body shouldNotContain FIT_ALPHA
    }

    private fun assertFragmentIsolation(f: BudgetHttpFixture) {
        val readsBeforeCust =
            f.recordService.counters.publishedReads
                .get()
        val custFrag =
            PagesHostDispatchTestSupport.rawHttp(
                f.port,
                "GET",
                "/_pages/fragment/${f.overPageId}/1/list_a/${f.fp}",
                CUSTOMER_HOST,
                extraHeaders = mapOf("HX-Current-URL" to "https://$CUSTOMER_HOST/over-two"),
            )
        custFrag.status shouldBe 200
        custFrag.body shouldContain FIT_ALPHA
        (
            f.recordService.counters.publishedReads
                .get() - readsBeforeCust
        ) shouldBe 1L

        val readsBeforePrev =
            f.recordService.counters.publishedReads
                .get()
        val prevFrag =
            PagesHostDispatchTestSupport.rawHttp(
                f.port,
                "GET",
                "${f.overScope}/fragment/list_a/${f.fp}",
                PREVIEW_HOST,
                extraHeaders = mapOf("Cookie" to f.overCookie),
            )
        prevFrag.status shouldBe 200
        prevFrag.body shouldContain FIT_ALPHA
        (
            f.recordService.counters.publishedReads
                .get() - readsBeforePrev
        ) shouldBe 1L
        assertStaticAndUnknownFragmentsZeroReads(f)
    }

    private fun assertStaticAndUnknownFragmentsZeroReads(f: BudgetHttpFixture) {
        val readsBeforeZero =
            f.recordService.counters.publishedReads
                .get()
        PagesHostDispatchTestSupport
            .rawHttp(
                f.port,
                "GET",
                "/_pages/fragment/${f.overPageId}/1/hdr/${f.fp}",
                CUSTOMER_HOST,
                extraHeaders = mapOf("HX-Current-URL" to "https://$CUSTOMER_HOST/over-two"),
            ).status shouldBe 200
        PagesHostDispatchTestSupport
            .rawHttp(f.port, "GET", "${f.overScope}/fragment/hdr/${f.fp}", PREVIEW_HOST, extraHeaders = mapOf("Cookie" to f.overCookie))
            .status shouldBe 200
        PagesHostDispatchTestSupport
            .rawHttp(
                f.port,
                "GET",
                "/_pages/fragment/${f.overPageId}/1/no_such_comp/${f.fp}",
                CUSTOMER_HOST,
                extraHeaders = mapOf("HX-Current-URL" to "https://$CUSTOMER_HOST/over-two"),
            ).status shouldBe 404
        PagesHostDispatchTestSupport
            .rawHttp(
                f.port,
                "GET",
                "${f.overScope}/fragment/no_such_comp/${f.fp}",
                PREVIEW_HOST,
                extraHeaders = mapOf("Cookie" to f.overCookie),
            ).status shouldBe 404
        f.recordService.counters.publishedReads
            .get() shouldBe readsBeforeZero
    }

    private fun assertPostgresLockTimeoutAndRecovery(
        f: BudgetHttpFixture,
        postgres: PostgreSQLContainer,
        budgetJdbcUrl: String,
        schema: String,
    ) {
        DriverManager.getConnection(budgetJdbcUrl, postgres.username, postgres.password).use { lockConn ->
            lockConn.autoCommit = false
            lockConn.createStatement().use { it.execute("""LOCK TABLE "$schema".published_content_records IN ACCESS EXCLUSIVE MODE""") }
            val readsBeforeCust =
                f.recordService.counters.publishedReads
                    .get()
            PagesHostDispatchTestSupport.rawHttp(f.port, "GET", "/fit-two", CUSTOMER_HOST).status shouldBe 503
            (
                f.recordService.counters.publishedReads
                    .get() - readsBeforeCust
            ) shouldBe 1L

            val readsBeforePrev =
                f.recordService.counters.publishedReads
                    .get()
            PagesHostDispatchTestSupport
                .rawHttp(f.port, "GET", f.fitScope, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to f.fitCookie))
                .status shouldBe 503
            (
                f.recordService.counters.publishedReads
                    .get() - readsBeforePrev
            ) shouldBe 1L
            lockConn.rollback()
        }
        PagesHostDispatchTestSupport.rawHttp(f.port, "GET", "/fit-two", CUSTOMER_HOST).status shouldBe 200
        PagesHostDispatchTestSupport
            .rawHttp(f.port, "GET", f.fitScope, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to f.fitCookie))
            .status shouldBe 200
    }

    private val activeLogins = AtomicReference<Map<String, StoreLogin>>(emptyMap())

    @TestConfiguration(proxyBeanMethods = false)
    class BudgetTestOverrides {
        @Bean
        @Primary
        fun budgetTestPreviewAuth(): LivePreviewAuthorizationPort =
            LivePreviewAuthorizationPort { _, _, _, sessionId, actorId ->
                LivePreviewAuthResult.Admitted(actorId ?: UUID.randomUUID(), sessionId ?: "sess-r41", PagesChannel.UI, true, null)
            }

        @Bean
        @Primary
        fun budgetTestContentStoreCredentials(): ContentStoreCredentials =
            PagesHostDispatchBudgetSeeding.inMemoryCredentials { activeLogins.get() }
    }

    @Suppress("LongParameterList")
    private fun bootEnrolledMixedApp(
        postgres: PostgreSQLContainer,
        jdbcUrl: String,
        redis: GenericContainer<*>,
        installationId: UUID,
        witnessTargetJson: String,
        enrollFile: Path,
        fleetFile: Path,
        fleetSha: String,
        ingressFile: Path,
        handoffPwFile: Path,
        recoveryFile: Path,
        maxProjectedBytes: Long,
        deadlineMs: Long,
        logins: Map<String, StoreLogin>,
    ): ServletWebServerApplicationContext {
        activeLogins.set(logins)
        val props =
            buildEnrolledProps(
                postgres,
                jdbcUrl,
                redis,
                installationId,
                witnessTargetJson,
                enrollFile,
                fleetFile,
                fleetSha,
                ingressFile,
                handoffPwFile,
                recoveryFile,
                maxProjectedBytes,
                deadlineMs,
            )
        return SpringApplicationBuilder(DatapipelinesApplication::class.java, BudgetTestOverrides::class.java)
            .properties(props)
            .run(
                "--server.port=0",
                "--management.server.port=0",
                "--datapipelines.pages.max-projected-bytes=$maxProjectedBytes",
                "--datapipelines.pages.deadline-ms=$deadlineMs",
                "--datapipelines.pages.max-source-bytes=256",
                "--datapipelines.pages.max-rows=1",
                "--datapipelines.pages.parallel-bindings=1",
                "--datapipelines.pages.installation-id=$installationId",
                "--datapipelines.pages.witness-target=$witnessTargetJson",
                "--datapipelines.pages.enrollment-file=$enrollFile",
            ) as ServletWebServerApplicationContext
    }

    @Suppress("LongParameterList")
    private fun buildEnrolledProps(
        postgres: PostgreSQLContainer,
        jdbcUrl: String,
        redis: GenericContainer<*>,
        installationId: UUID,
        witnessTargetJson: String,
        enrollFile: Path,
        fleetFile: Path,
        fleetSha: String,
        ingressFile: Path,
        handoffPwFile: Path,
        recoveryFile: Path,
        maxProjectedBytes: Long,
        deadlineMs: Long,
    ): Map<String, Any> =
        mapOf(
            "SERVER_PORT" to "0",
            "server.port" to "0",
            "MANAGEMENT_SERVER_PORT" to "0",
            "management.server.port" to "0",
            "SPRING_DATASOURCE_URL" to jdbcUrl,
            "SPRING_DATASOURCE_USERNAME" to postgres.username,
            "SPRING_DATASOURCE_PASSWORD" to postgres.password,
            "spring.datasource.url" to jdbcUrl,
            "spring.datasource.username" to postgres.username,
            "spring.datasource.password" to postgres.password,
            "DATAPIPELINES_REDIS_HOST" to redis.host,
            "DATAPIPELINES_REDIS_PORT" to redis.getMappedPort(6379).toString(),
            "DATAPIPELINES_REDIS_PASSWORD" to "",
            "datapipelines.redis.host" to redis.host,
            "datapipelines.redis.port" to redis.getMappedPort(6379).toString(),
            "datapipelines.redis.password" to "",
            "DATAPIPELINES_JWT_SECRET" to "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE=",
            "datapipelines.jwt.secret" to "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE=",
            "DATAPIPELINES_DB_ENCRYPTION_KEY" to "dGVzdC1kYi1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyE=",
            "datapipelines.db.encryption-key" to "dGVzdC1kYi1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyE=",
            "DATAPIPELINES_AUTH_LOCAL_ENABLED" to "true",
            "datapipelines.auth.local.enabled" to "true",
            "DATAPIPELINES_AUTH_BASE_URL" to "https://$PLATFORM_HOST",
            "datapipelines.auth.base-url" to "https://$PLATFORM_HOST",
            "datapipelines.org.currency.code" to "USD",
            "datapipelines.pages.preview-origin" to "https://$PREVIEW_HOST",
            "datapipelines.pages.ingress-listeners" to
                "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32",
            "DATAPIPELINES_PAGES_MAX_PROJECTED_BYTES" to maxProjectedBytes.toString(),
            "DATAPIPELINES_PAGES_DEADLINE_MS" to deadlineMs.toString(),
            "DATAPIPELINES_PAGES_PARALLEL_BINDINGS" to "1",
            "DATAPIPELINES_PAGES_INSTALLATION_ID" to installationId.toString(),
            "DATAPIPELINES_PAGES_WITNESS_TARGET" to witnessTargetJson,
            "DATAPIPELINES_PAGES_ENROLLMENT_FILE" to enrollFile.toString(),
            "datapipelines.pages.max-projected-bytes" to maxProjectedBytes.toString(),
            "datapipelines.pages.deadline-ms" to deadlineMs.toString(),
            "datapipelines.pages.parallel-bindings" to "1",
            "datapipelines.pages.installation-id" to installationId.toString(),
            "datapipelines.pages.witness-target" to witnessTargetJson,
            "datapipelines.pages.enrollment-file" to enrollFile.toString(),
            "DP_PAGES_ADMISSION_MODE" to "enrolled",
            "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toString(),
            "DP_PAGES_FLEET_CAPABILITIES_SHA256" to fleetSha,
            PagesHostDispatchConfiguration.INGRESS_FILE_ENV to ingressFile.toString(),
            PagesHostDispatchConfiguration.HANDOFF_PASSWORD_FILE_ENV to handoffPwFile.toString(),
            PagesHostDispatchConfiguration.PREVIEW_RECOVERY_FILE_ENV to recoveryFile.toString(),
            "spring.main.allow-bean-definition-overriding" to "true",
        )

    @Suppress("LongParameterList")
    private fun exchangePreviewCookieOverHttp(
        port: Int,
        handoffPort: PreviewHandoffPort,
        installationId: UUID,
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        digest: String,
    ): String {
        val now = System.currentTimeMillis() / 1000L
        val snap =
            PreviewSnapshot(
                handoffId = UUID.randomUUID(),
                installationId = installationId,
                workspaceId = workspaceId,
                siteId = siteId,
                pageId = pageId,
                pageVersion = 1,
                bodyHash = digest,
                actorId = UUID.randomUUID(),
                sessionId = "sess-r41",
                channel = PagesChannel.UI,
                query = emptyMap(),
                positions = emptyMap(),
                detail = null,
                createdAtEpochSeconds = now,
                expiresAtEpochSeconds = now + 240L,
                recoveryGeneration = 1L,
            )
        val token = (handoffPort.mint(snap, 240L) as PreviewMintResult.Minted).token
        val exch =
            PagesHostDispatchTestSupport.rawHttp(
                port,
                "POST",
                "/preview/exchange",
                PREVIEW_HOST,
                "application/json",
                """{"handoff":"$token"}""",
            )
        exch.status shouldBe 303
        return requireNotNull(exch.header("set-cookie")).substringBefore(';')
    }
}

private object HttpMixedChecks {
    fun assertMixedControls(
        f: BudgetHttpFixture,
        postgres: PostgreSQLContainer,
        url: String,
        schema: String,
    ) {
        for ((route, preview) in f.mixed) {
            val customer = { PagesHostDispatchTestSupport.rawHttp(f.port, "GET", route, CUSTOMER_HOST) }
            val draft = {
                PagesHostDispatchTestSupport.rawHttp(
                    f.port,
                    "GET",
                    preview.first,
                    PREVIEW_HOST,
                    extraHeaders =
                        mapOf("Cookie" to preview.second),
                )
            }
            val pipelineFirst = route.startsWith("/pipe")
            if (!pipelineFirst) updateItems(postgres, url + "_items", FIT_BETA_1, FIT_BETA_2)
            for (read in listOf(customer, draft)) {
                val result = read()
                assertMixedResponse(route, read === draft, result)
                if (route.endsWith("-fit") && !route.startsWith("/optional")) {
                    assertBlockedMixed(f, postgres, url, schema, pipelineFirst, read)
                    read().status shouldBe 200
                }
            }
        }
    }

    private fun assertMixedResponse(
        route: String,
        isPreview: Boolean,
        result: RawHttpResponse,
    ) {
        if (route.endsWith("-over")) {
            result.status shouldBe 413
            result.body shouldNotContain FIT_ALPHA
            result.body shouldNotContain FIT_BETA_1
            result.body shouldNotContain FIT_BETA_2
            if (isPreview) {
                result.body shouldContain "max-projected-bytes"
            } else {
                result.body shouldNotContain "max-projected-bytes"
            }
        } else {
            result.status shouldBe 200
            if (route.startsWith("/optional")) {
                result.body shouldNotContain FIT_ALPHA
                result.body shouldNotContain "InvalidSecond"
            } else {
                result.body shouldContain FIT_ALPHA
            }
            result.body shouldContain FIT_BETA_1
            if (route.startsWith("/optional")) result.body shouldNotContain "X".repeat(64)
        }
    }

    private fun assertBlockedMixed(
        f: BudgetHttpFixture,
        postgres: PostgreSQLContainer,
        url: String,
        schema: String,
        pipelineFirst: Boolean,
        read: () -> RawHttpResponse,
    ) {
        val content = """"$schema".published_content_records"""
        val items = url + "_items"
        val first = if (pipelineFirst) items to "budget_items" else url to content
        val second = if (pipelineFirst) url to content else items to "budget_items"
        val reads =
            f.recordService.counters.publishedReads
                .get()
        withTableLock(postgres, first) { lock ->
            val task =
                java.util.concurrent.CompletableFuture
                    .supplyAsync(read)
            awaitLockAndCleanup(lock, task)
            f.recordService.counters.publishedReads
                .get() - reads shouldBe if (pipelineFirst) 0L else 1L
        }
        assertSplitTimeout(postgres, first, second, read)
        if (!pipelineFirst) assertSplitTimeout(postgres, url to """"$schema".content_store_state""", first, read)
        for (table in listOf("shapes", "site_exposure_grants")) {
            withTableLock(postgres, url to table) { lock ->
                awaitLockAndCleanup(
                    lock,
                    java.util.concurrent.CompletableFuture
                        .supplyAsync(read),
                )
            }
        }
    }

    private fun withTableLock(
        postgres: PostgreSQLContainer,
        target: Pair<String, String>,
        check: (java.sql.Connection) -> Unit,
    ) {
        DriverManager.getConnection(target.first, postgres.username, postgres.password).use { lock ->
            lock.autoCommit = false
            lock.createStatement().use { it.execute("LOCK TABLE ${target.second} IN ACCESS EXCLUSIVE MODE") }
            try {
                check(lock)
            } finally {
                lock.rollback()
            }
        }
    }

    private fun assertSplitTimeout(
        postgres: PostgreSQLContainer,
        first: Pair<String, String>,
        second: Pair<String, String>,
        request: () -> RawHttpResponse,
    ) {
        withTableLock(postgres, first) { lead ->
            withTableLock(postgres, second) { tail ->
                val start = System.nanoTime()
                val task =
                    java.util.concurrent.CompletableFuture
                        .supplyAsync(request)
                awaitStart(lead, task, start)
                val remaining =
                    350L -
                        java.util.concurrent.TimeUnit.NANOSECONDS
                            .toMillis(System.nanoTime() - start)
                if (remaining > 0) Thread.sleep(remaining)
                lead.rollback()
                awaitLockAndCleanup(tail, task, start)
            }
        }
    }

    private fun updateItems(
        postgres: PostgreSQLContainer,
        url: String,
        first: String,
        second: String,
    ) {
        DriverManager.getConnection(url, postgres.username, postgres.password).use { db ->
            db.createStatement().use { it.execute("TRUNCATE budget_items") }
            db.prepareStatement("INSERT INTO budget_items VALUES (1, ?), (2, ?)").use { st ->
                st.setString(1, first)
                st.setString(2, second)
                st.executeUpdate()
            }
        }
    }

    private fun awaitStart(
        lock: java.sql.Connection,
        task: java.util.concurrent.CompletableFuture<RawHttpResponse>,
        start: Long,
    ): Int {
        val stop = start + 850_000_000L
        lock.createStatement().use { st ->
            while (System.nanoTime() < stop && !task.isDone) {
                st.execute("SELECT pg_stat_clear_snapshot()")
                val pid = blockedPid(st)
                if (pid != null) return pid
                Thread.sleep(5)
            }
        }
        error("No PostgreSQL lock wait observed before deadline")
    }

    private fun blockedPid(statement: java.sql.Statement): Int? =
        statement
            .executeQuery(
                "SELECT pid FROM pg_stat_activity WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid)) AND wait_event_type = 'Lock'",
            ).use { rs -> if (rs.next()) rs.getInt(1) else null }

    private fun awaitLockAndCleanup(
        lock: java.sql.Connection,
        task: java.util.concurrent.CompletableFuture<RawHttpResponse>,
        start: Long = System.nanoTime(),
    ) {
        val pid = awaitStart(lock, task, start)
        lock.createStatement().use { st ->
            val response = task.get(850L, java.util.concurrent.TimeUnit.MILLISECONDS)
            response.status shouldBe 503
            response.body shouldNotContain FIT_ALPHA
            response.body shouldNotContain FIT_BETA_1
            st.execute("SELECT pg_stat_clear_snapshot()")
            val sql = "SELECT count(*) FROM pg_stat_activity WHERE pid = $pid AND (state='active' OR xact_start IS NOT NULL)"
            st.executeQuery(sql).use { rs ->
                check(rs.next())
                rs.getInt(1) shouldBe 0
            }
            val elapsed =
                java.util.concurrent.TimeUnit.NANOSECONDS
                    .toMillis(System.nanoTime() - start)
            println("HTTP blocked backend=$pid status=${response.status} elapsedMs=$elapsed activeOrInTransaction=0")
            check(System.nanoTime() - start < 850_000_000L)
        }
    }
}
