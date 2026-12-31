package co.datapipelines.browser

import co.datapipelines.web.config.PagesEditorialBoundaryProbe
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.springframework.context.ApplicationContext
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Wires and calibrates all 8 distinct live-execution production boundaries in the booted browser
 * server with zero manual counter increments in test code (#1354-r2.9):
 * 1. root unrecorded pipeline execution (`PagesSourceReader.onExecutionStarted`)
 * 2. nested sub-pipeline execution (`UnrecordedSubPipelineRunner` proxy)
 * 3. release/selection probe execution (`SourceReader.read` with `ReadPurpose.PROBE`)
 * 4. working record read (`RecordService.counters.workingReads`)
 * 5. published record read (`RecordService.counters.publishedReads`)
 * 6. record write (`RecordService.counters.writes`)
 * 7. result cache (`ResultStore` proxy)
 * 8. outbound JDBC/datasource query execution (`DatasourceRegistry.acquireCertifiedConnection`/`poolFor` proxy)
 */
internal class PagesAuthoringBrowserProbe(
    private val context: ApplicationContext,
) : AutoCloseable {
    data class SeededCalibrationSources(
        val datasourceName: String,
        val datasourceIncarnation: UUID,
        val childPipelineName: String,
        val childPipelineDigest: String,
        val parentPipelineName: String,
        val parentPipelineDigest: String,
        val pagedPipelineName: String,
        val shapeName: String,
        val shapeDigest: String,
        val customerDbName: String,
        val customerRoRole: String,
    ) : AutoCloseable {
        override fun close() {
            DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                db.createStatement().use { st ->
                    runCatching { st.execute("""DROP DATABASE IF EXISTS "$customerDbName" WITH (FORCE)""") }
                    runCatching { st.execute("""DROP ROLE IF EXISTS "$customerRoRole"""") }
                }
            }
        }
    }

    private val rootPipeline = AtomicLong(0)
    private val nestedPipeline = AtomicLong(0)
    private val probePipeline = AtomicLong(0)
    private val resultCache = AtomicLong(0)
    private val outboundAdapter = AtomicLong(0)

    private val compiler = context.getBean("designCompilation")
    private val sourceReader = context.getBean("pagesSourceReader")
    private val executorFactory = context.getBean("pagesUnrecordedExecutorFactory")
    private val recordService = context.getBean("recordService")

    private val recordCountersObj = recordService.javaClass.getMethod("getCounters").invoke(recordService)
    private val recordWrites =
        recordCountersObj.javaClass.getMethod("getWrites").invoke(recordCountersObj) as AtomicLong
    private val workingRecordReads =
        recordCountersObj.javaClass.getMethod("getWorkingReads").invoke(recordCountersObj) as AtomicLong
    private val publishedRecordReads =
        recordCountersObj.javaClass.getMethod("getPublishedReads").invoke(recordCountersObj) as AtomicLong

    private val compilerReaderField: Field = findField(compiler.javaClass, "reader")
    private val srOnExecField: Field = findField(sourceReader.javaClass, "onExecutionStarted")
    private val srSubRunnerField: Field = findField(sourceReader.javaClass, "subPipelineRunner")
    private val srAdmissionField: Field = findField(sourceReader.javaClass, "admission")
    private val efSubRunnerField: Field = findField(executorFactory.javaClass, "subPipelineRunner")
    private val efResultStoreField: Field = findField(executorFactory.javaClass, "resultStore")
    private val efDsRegistryField: Field = findField(executorFactory.javaClass, "datasourceRegistry")

    private val origCompilerReader = compilerReaderField.get(compiler)
    private val origOnExec = srOnExecField.get(sourceReader)
    private val origSrSubRunner = srSubRunnerField.get(sourceReader)
    private val origSrAdmission = srAdmissionField.get(sourceReader)
    private val origEfSubRunner = efSubRunnerField.get(executorFactory)
    private val origResultStore = efResultStoreField.get(executorFactory)
    private val origDsRegistry = efDsRegistryField.get(executorFactory)

    private var editorialProbe: PagesEditorialBoundaryProbe? = null
    private var readerProxy: Any? = null
    private var subRunnerProxy: Any? = null
    private var resultStoreProxy: Any? = null
    private var dsRegistryProxy: Any? = null

    fun install() {
        val srOnExecHook: () -> Unit = {
            rootPipeline.incrementAndGet()
            @Suppress("UNCHECKED_CAST")
            (origOnExec as? Function0<Unit>)?.invoke()
        }
        srOnExecField.set(sourceReader, srOnExecHook)

        val subRunnerType = efSubRunnerField.type
        subRunnerProxy =
            Proxy.newProxyInstance(subRunnerType.classLoader, arrayOf(subRunnerType)) { _, method, args ->
                if (method.name == "run") nestedPipeline.incrementAndGet()
                invokeUnwrapping(method, origEfSubRunner, args)
            }
        efSubRunnerField.set(executorFactory, subRunnerProxy)
        srSubRunnerField.set(sourceReader, subRunnerProxy)

        val readerType = compilerReaderField.type
        readerProxy =
            Proxy.newProxyInstance(readerType.classLoader, arrayOf(readerType)) { _, method, args ->
                if (method.name == "read" && args != null && args.isNotEmpty()) {
                    val purpose =
                        args[0]
                            .javaClass
                            .getMethod("getPurpose")
                            .invoke(args[0])
                            .toString()
                    if (purpose == "PROBE") probePipeline.incrementAndGet()
                }
                invokeUnwrapping(method, origCompilerReader, args)
            }
        compilerReaderField.set(compiler, readerProxy)

        val rsType = efResultStoreField.type
        resultStoreProxy =
            Proxy.newProxyInstance(rsType.classLoader, arrayOf(rsType)) { _, method, args ->
                if (method.name in RESULT_STORE_OPS) resultCache.incrementAndGet()
                invokeUnwrapping(method, origResultStore, args)
            }
        efResultStoreField.set(executorFactory, resultStoreProxy)

        val dsType = efDsRegistryField.type
        dsRegistryProxy =
            Proxy.newProxyInstance(dsType.classLoader, arrayOf(dsType)) { _, method, args ->
                if (method.name in OUTBOUND_DS_OPS) outboundAdapter.incrementAndGet()
                invokeUnwrapping(method, origDsRegistry, args)
            }
        efDsRegistryField.set(executorFactory, dsRegistryProxy)
    }

    /**
     * Proves calibration fails when one boundary probe (`nestedPipeline`) is disconnected, then reconnects
     * it, drives every boundary through a real successful production caller, asserts all 8 > 0, and resets to 0.
     */
    fun calibrateWithFalsificationAndReset(
        workspaceId: UUID,
        sources: SeededCalibrationSources,
    ) {
        // 1. Negative falsification control: disconnect nestedPipeline probe alone -> calibration MUST fail!
        srSubRunnerField.set(sourceReader, origSrSubRunner)
        efSubRunnerField.set(executorFactory, origEfSubRunner)
        try {
            resetAll()
            driveAllRealProductionCallers(workspaceId, sources)
            nestedPipeline.get() shouldBe 0L
            shouldThrow<AssertionError> { assertAllEightPositive() }
        } finally {
            srSubRunnerField.set(sourceReader, subRunnerProxy)
            efSubRunnerField.set(executorFactory, subRunnerProxy)
        }

        // 2. Positive calibration with all 8 probes connected -> every counter > 0 from real production callers!
        resetAll()
        driveAllRealProductionCallers(workspaceId, sources)
        assertAllEightPositive()

        // 3. Reset all 8 counters to 0 before the browser authoring journey begins.
        resetAll()
        assertAllEightZero()
    }

    fun assertAllEightPositive() {
        rootPipeline.get() shouldBeGreaterThan 0L
        nestedPipeline.get() shouldBeGreaterThan 0L
        probePipeline.get() shouldBeGreaterThan 0L
        workingRecordReads.get() shouldBeGreaterThan 0L
        publishedRecordReads.get() shouldBeGreaterThan 0L
        recordWrites.get() shouldBeGreaterThan 0L
        resultCache.get() shouldBeGreaterThan 0L
        outboundAdapter.get() shouldBeGreaterThan 0L
    }

    fun resetAll() {
        rootPipeline.set(0L)
        nestedPipeline.set(0L)
        probePipeline.set(0L)
        resultCache.set(0L)
        outboundAdapter.set(0L)
        recordCountersObj.javaClass.getMethod("reset").invoke(recordCountersObj)
    }

    fun assertAllEightZero() {
        rootPipeline.get() shouldBe 0L
        nestedPipeline.get() shouldBe 0L
        probePipeline.get() shouldBe 0L
        workingRecordReads.get() shouldBe 0L
        publishedRecordReads.get() shouldBe 0L
        recordWrites.get() shouldBe 0L
        resultCache.get() shouldBe 0L
        outboundAdapter.get() shouldBe 0L
    }

    override fun close() {
        compilerReaderField.set(compiler, origCompilerReader)
        srOnExecField.set(sourceReader, origOnExec)
        srSubRunnerField.set(sourceReader, origSrSubRunner)
        srAdmissionField.set(sourceReader, origSrAdmission)
        efSubRunnerField.set(executorFactory, origEfSubRunner)
        efResultStoreField.set(executorFactory, origResultStore)
        efDsRegistryField.set(executorFactory, origDsRegistry)
        runCatching { editorialProbe?.close() }
        editorialProbe = null
    }

    private fun driveAllRealProductionCallers(
        workspaceId: UUID,
        sources: SeededCalibrationSources,
    ) {
        // Boundaries 1 (root), 2 (nested), 3 (probe), 8 (outbound JDBC):
        // Run real SourceReader.read(purpose=PROBE) on parent pipeline -> child DQL pipeline -> certified PG datasource!
        driveRealNestedPipelineProbe(workspaceId, sources)

        // Boundaries 4 (working record read), 5 (published record read), 6 (record write):
        // Run real PostgreSQL content-store RecordService.execute + readWorkingPreview + readPublished!
        runCatching { editorialProbe?.close() }
        val installSql = loadContentStoreInstallSql()
        val probe =
            PagesEditorialBoundaryProbe::class.java
                .getMethod(
                    "calibrateAndReset",
                    recordService.javaClass,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                ).invoke(
                    null,
                    recordService,
                    SharedBrowserE2e.jdbcUrl,
                    SharedBrowserE2e.username,
                    SharedBrowserE2e.password,
                    installSql,
                ) as PagesEditorialBoundaryProbe
        editorialProbe = probe
        // calibrateAndReset verified all 3 > 0 and reset them; drive one real write/working/published pass without reset
        // so assertAllEightPositive() observes live > 0 on all 8 simultaneously!
        driveEditorialLivePass(probe)

        // Boundary 7 (result cache): invoke real ResultStore.describe(ResultReference.ExecutionSpecific(...)) on proxied bean!
        val rsProxy = checkNotNull(resultStoreProxy)
        val execRefClass = Class.forName("co.datapipelines.executor.ResultReference\$ExecutionSpecific")
        val ref = execRefClass.getConstructor(UUID::class.java).newInstance(UUID.randomUUID())
        val refInterface = Class.forName("co.datapipelines.executor.ResultReference")
        rsProxy.javaClass.getMethod("describe", refInterface, Int::class.javaObjectType).invoke(rsProxy, ref, 10)
    }

    private fun driveEditorialLivePass(probe: PagesEditorialBoundaryProbe) {
        val readLiveMethod =
            PagesEditorialBoundaryProbe::class.java.getMethod(
                "readLivePublished",
                recordService.javaClass,
                Int::class.javaPrimitiveType,
            )
        check((readLiveMethod.invoke(probe, recordService, 10) as Int) >= 1) { "Published read returned 0 rows" }
        // Invoke private executeCalibrationCalls on PagesEditorialBoundaryProbe companion to drive real write + working + published!
        val probeSchema = findField(probe.javaClass, "schema").get(probe) as String
        val probeSiteId = findField(probe.javaClass, "siteId").get(probe) as UUID
        val probeShape = findField(probe.javaClass, "shape").get(probe)
        val probeWriterRole = findField(probe.javaClass, "writerRole").get(probe) as String
        val companionField = PagesEditorialBoundaryProbe::class.java.getField("Companion")
        val companion = companionField.get(null)
        val execMethod =
            companion.javaClass.declaredMethods
                .single { it.name == "executeCalibrationCalls" }
                .apply { isAccessible = true }
        val presClass = Class.forName("co.datapipelines.pages.PagesPresentations")
        val pres = presClass.getMethod("productionDefault", String::class.java).invoke(presClass.getField("INSTANCE").get(null), null)
        // Re-fetch bindingId from content_store_state so executeCalibrationCalls writes a real second record cleanly.
        val bindingId =
            DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                db.prepareStatement("""SELECT binding_id FROM "$probeSchema".content_store_state LIMIT 1""").use { st ->
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.getObject(1, UUID::class.java)
                    }
                }
            }
        val wsId =
            DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                db.prepareStatement("""SELECT workspace_id FROM "$probeSchema".content_store_state LIMIT 1""").use { st ->
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.getObject(1, UUID::class.java)
                    }
                }
            }
        // Clear previous cal-1 create request/record so executeCalibrationCalls creates & publishes cleanly!
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            db.createStatement().use { st ->
                st.execute(
                    """TRUNCATE TABLE "$probeSchema".published_content_records, "$probeSchema".content_record_revisions, """ +
                        """"$probeSchema".content_create_requests, "$probeSchema".content_records CASCADE""",
                )
            }
        }
        check(probeWriterRole.isNotBlank())
        execMethod.invoke(companion, recordService, probe, wsId, bindingId, probeSiteId, probeShape, pres)
    }

    @Suppress("LongMethod")
    private fun driveRealNestedPipelineProbe(
        workspaceId: UUID,
        sources: SeededCalibrationSources,
    ) {
        val admissionInterface = Class.forName("co.datapipelines.application.pages.PagesExecutionAdmission")
        val handleInterface = Class.forName("co.datapipelines.application.pages.PagesExecutionAdmissionHandle")
        val admittedClass = Class.forName("co.datapipelines.application.pages.PagesAdmissionAcquireResult\$Admitted")
        val allowingAdmission =
            Proxy.newProxyInstance(admissionInterface.classLoader, arrayOf(admissionInterface)) { _, method, args ->
                if (method.name == "acquire") {
                    val scope = args[0]
                    val deadline = scope.javaClass.getMethod("getDeadlineNanos").invoke(scope) as Long
                    val handle =
                        Proxy.newProxyInstance(handleInterface.classLoader, arrayOf(handleInterface)) { _, hm, _ ->
                            when (hm.name) {
                                "getAdmissionId" -> "cal-browser-${UUID.randomUUID()}"
                                "getDeadlineNanos" -> deadline
                                "isCurrent" -> true
                                "close" -> Unit
                                else -> null
                            }
                        }
                    admittedClass.getConstructor(handleInterface).newInstance(handle)
                } else {
                    null
                }
            }
        srAdmissionField.set(sourceReader, allowingAdmission)
        try {
            val proxy = checkNotNull(readerProxy)
            val readMethod = proxy.javaClass.methods.single { it.name == "read" }
            val reqClass = readMethod.parameterTypes.single()
            val ctor = reqClass.constructors.single()
            val purposeClass = ctor.parameterTypes[1]
            val probePurpose = purposeClass.enumConstants.single { it.toString() == "PROBE" }
            val pinClass = Class.forName("co.datapipelines.pages.DesignPin")
            val pin =
                pinClass
                    .getConstructor(
                        String::class.java,
                        String::class.java,
                        Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType,
                        String::class.java,
                    ).newInstance("pipeline", sources.parentPipelineName, 1, true, sources.parentPipelineDigest)
            val cancelInterface = ctor.parameterTypes[10]
            val cancel = Proxy.newProxyInstance(cancelInterface.classLoader, arrayOf(cancelInterface)) { _, _, _ -> false }
            val req =
                ctor.newInstance(
                    workspaceId.toString(),
                    probePurpose,
                    listOf(pin),
                    listOf("${sources.datasourceName}=${sources.datasourceIncarnation}"),
                    emptyMap<String, Any>(),
                    mapOf("label" to "label"),
                    listOf("id"),
                    0L,
                    10,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(15),
                    cancel,
                    1_048_576L,
                    1_048_576L,
                )
            val outcome = readMethod.invoke(proxy, req)
            check(outcome.javaClass.simpleName == "Rows") {
                "Expected Rows from real nested pipeline probe, got $outcome " +
                    "(lastSubError=$lastSubError cause=${lastSubError?.cause})"
            }
            val rowsInterface = Class.forName("co.datapipelines.pages.ProjectedRows")
            val rowsObj = outcome.javaClass.getMethod("getRows").invoke(outcome)
            try {
                val firstRow = rowsInterface.getMethod("next").invoke(rowsObj)
                check(firstRow != null) { "Expected >= 1 row from real nested pipeline probe" }
            } finally {
                rowsInterface.getMethod("close").invoke(rowsObj)
            }
        } finally {
            srAdmissionField.set(sourceReader, origSrAdmission)
        }
    }

    private var lastSubError: Throwable? = null

    private fun invokeUnwrapping(
        method: java.lang.reflect.Method,
        target: Any,
        args: Array<Any?>?,
    ): Any? =
        try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (e: InvocationTargetException) {
            lastSubError = e.targetException
            throw e.targetException
        }

    private fun findField(
        type: Class<*>,
        name: String,
    ): Field {
        var cur: Class<*>? = type
        while (cur != null) {
            runCatching { return cur.getDeclaredField(name).apply { isAccessible = true } }
            cur = cur.superclass
        }
        error("Field '$name' not found on ${type.name}")
    }

    private fun loadContentStoreInstallSql(): String {
        val prop = System.getProperty("dp.pages.contentStoreInstallSql")
        if (!prop.isNullOrBlank()) return Files.readString(File(prop).toPath())
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        val root = checkNotNull(dir) { "Could not locate repository root" }.toPath()
        return Files.readString(root.resolve("modules/pages-store/src/main/resources/content-store/v1/install.sql"))
    }

    companion object {
        private val RESULT_STORE_OPS =
            setOf(
                "materialize",
                "materializeRows",
                "materializeFill",
                "materializeFillRows",
                "describe",
                "page",
                "verifyComplete",
                "discard",
            )
        private val OUTBOUND_DS_OPS = setOf("acquireCertifiedConnection", "poolFor", "resolveCertifiedPool")

        /**
         * Seeds a certified PG datasource, SQL template, child DQL pipeline, parent nested pipeline,
         * and released record shape in [workspaceId] so both real 8-boundary calibration AND browser
         * page designs with real pipeline + record bindings work cleanly.
         */
        @Suppress("LongMethod", "CyclomaticComplexMethod")
        fun seedCalibrationSources(
            context: ApplicationContext,
            workspaceId: UUID,
            ownerEmail: String,
        ): SeededCalibrationSources {
            val tag =
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(6)
            val dsName = "brw_pg_$tag"
            val tplName = "calib/sql-$tag"
            val childPipeName = "calib/child-$tag"
            val parentPipeName = "calib/parent-$tag"
            val pagedTplName = "calib/paged-sql-$tag"
            val pagedPipeName = "calib/paged-$tag"
            val shapeName = "StaffRow$tag"
            val custDbName = "brw_cust_$tag"
            val custRoRole = "brw_ro_$tag"
            val custRoPass = "RoPass1354!$tag"

            DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                db.createStatement().use { st ->
                    st.execute("""CREATE ROLE "$custRoRole" LOGIN PASSWORD '$custRoPass' NOSUPERUSER""")
                    st.execute("""CREATE DATABASE "$custDbName"""")
                    st.execute("""GRANT CONNECT ON DATABASE "$custDbName" TO "$custRoRole"""")
                }
            }
            val baseJdbc = SharedBrowserE2e.jdbcUrl.substringBefore("?")
            val custJdbcUrl = baseJdbc.substringBeforeLast("/") + "/$custDbName"
            DriverManager.getConnection(custJdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                db.createStatement().use { st ->
                    st.execute("""GRANT USAGE ON SCHEMA public TO "$custRoRole"""")
                }
            }

            val ownerId =
                DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                    db.prepareStatement("SELECT id FROM users WHERE email = ?").use { st ->
                        st.setString(1, ownerEmail)
                        st.executeQuery().use { rs ->
                            check(rs.next())
                            rs.getObject(1, UUID::class.java)
                        }
                    }
                }

            // 1. Register PG datasource via DatasourceRegistry bean on dedicated business DB & RO login.
            val dsRegistry = context.getBean("datasourceRegistry")
            val dsClass = Class.forName("co.datapipelines.datasources.Datasource")
            val dialectClass = Class.forName("co.datapipelines.typesystem.Dialect")
            val credKindClass = Class.forName("co.datapipelines.datasources.CredentialKind")
            val propsClass = Class.forName("co.datapipelines.datasources.DatasourceProperties")
            val pgDialect = dialectClass.enumConstants.single { it.toString() == "POSTGRES" }
            val passwordKind = credKindClass.enumConstants.single { it.toString() == "PASSWORD" }
            val defaultProps = propsClass.getDeclaredConstructor().newInstance()
            val ctor = dsClass.constructors.single { it.parameterCount == 15 }
            val dsObj =
                ctor.newInstance(
                    dsName,
                    dsName,
                    null,
                    pgDialect,
                    custJdbcUrl,
                    custRoRole,
                    passwordKind,
                    custRoPass,
                    null,
                    defaultProps,
                    true,
                    workspaceId,
                    null,
                    emptyList<String>(),
                    null,
                )
            val saveDs = dsRegistry.javaClass.methods.first { it.name == "save" && it.parameterCount == 2 }
            saveDs.invoke(dsRegistry, dsObj, ownerId)

            // 2. Certify datasource in V85 pages_source_certifications as DB owner + seed template, child/parent pipelines, & shape.
            var incarnationId: UUID
            var childDigest: String
            var parentDigest: String
            var shapeDigest: String
            DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                db.autoCommit = false
                var dsGen = 1L
                incarnationId =
                    db.prepareStatement("SELECT incarnation_id, generation FROM datasources WHERE name = ?").use { st ->
                        st.setString(1, dsName)
                        st.executeQuery().use { rs ->
                            check(rs.next())
                            dsGen = rs.getLong(2)
                            rs.getObject(1, UUID::class.java)
                        }
                    }
                db
                    .prepareStatement(
                        "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) " +
                            "VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                    ).use { st ->
                        st.setString(1, dsName)
                        st.setObject(2, workspaceId)
                        st.setObject(3, ownerId)
                        st.executeUpdate()
                    }
                db
                    .prepareStatement(
                        "INSERT INTO pages_source_certifications(incarnation_id, generation, certified_by, evidence_ref) " +
                            "VALUES (?, ?, 'browser-cal', 'cal-cert')",
                    ).use { st ->
                        st.setObject(1, incarnationId)
                        st.setLong(2, dsGen)
                        st.executeUpdate()
                    }

                // Released SQL template for nested calibration (0 params, executes real PG query through child->parent!)
                val sqlBody = "SELECT 1 AS id, CAST('LivePgMarker' AS text) AS label"
                val tplHash = sha256Hex(sqlBody.toByteArray())
                val tplId = UUID.randomUUID()
                db
                    .prepareStatement(
                        "INSERT INTO templates(id, name, display_name, description, current_version, workspace_id, created_by) " +
                            "VALUES (?, ?, ?, '', 1, ?, ?)",
                    ).use { st ->
                        st.setObject(1, tplId)
                        st.setString(2, tplName)
                        st.setString(3, tplName)
                        st.setObject(4, workspaceId)
                        st.setObject(5, ownerId)
                        st.executeUpdate()
                    }
                db
                    .prepareStatement(
                        "INSERT INTO template_versions(template_id, version, engine, dialect, is_library, imports_json, " +
                            "body, body_hash, status, created_by, released_by, released_at) " +
                            "VALUES (?, 1, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, ?, ?, 'RELEASED', ?, ?, NOW())",
                    ).use { st ->
                        st.setObject(1, tplId)
                        st.setString(2, sqlBody)
                        st.setString(3, tplHash)
                        st.setObject(4, ownerId)
                        st.setObject(5, ownerId)
                        st.executeUpdate()
                    }

                // Released child DQL pipeline
                val childBody =
                    """{"schema_version":1,"name":"$childPipeName","display_name":"Child","description":"Calib child","settings":{},""" +
                        """"parameters":{},"nodes":[{"id":"q","type":"DQL","description":"Read","source":"$dsName",""" +
                        """"template":{"id":"$tplName","version":1},"depends_on":[],"output":{"target":"caller"}}]}"""
                val childId = UUID.randomUUID()
                childDigest = insertReleasedPipeline(db, workspaceId, childId, childPipeName, childBody, ownerId)

                // Released parent PIPELINE calling child@1
                val parentBody =
                    """{"schema_version":1,"name":"$parentPipeName","display_name":"Parent","description":"Calib parent","settings":{},""" +
                        """"parameters":{},"nodes":[{"id":"call","type":"PIPELINE","description":"Call child",""" +
                        """"pipeline":{"name":"$childPipeName","version":1},"parameters":{},""" +
                        """"depends_on":[],"output":{"target":"caller"}}]}"""
                val parentId = UUID.randomUUID()
                parentDigest = insertReleasedPipeline(db, workspaceId, parentId, parentPipeName, parentBody, ownerId)

                // Released paged SQL template & DQL pipeline for bound page designs (paging offset_input/limit_input + query input q).
                val pagedSql = "SELECT 1 AS id, CAST(COALESCE(:q, 'LivePgMarker') AS text) AS label OFFSET :start_row LIMIT :fetch_rows"
                val pagedTplId = UUID.randomUUID()
                db
                    .prepareStatement(
                        "INSERT INTO templates(id, name, display_name, description, current_version, workspace_id, created_by) " +
                            "VALUES (?, ?, ?, '', 1, ?, ?)",
                    ).use { st ->
                        st.setObject(1, pagedTplId)
                        st.setString(2, pagedTplName)
                        st.setString(3, pagedTplName)
                        st.setObject(4, workspaceId)
                        st.setObject(5, ownerId)
                        st.executeUpdate()
                    }
                db
                    .prepareStatement(
                        "INSERT INTO template_versions(template_id, version, engine, dialect, is_library, imports_json, " +
                            "body, body_hash, status, created_by, released_by, released_at) " +
                            "VALUES (?, 1, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, ?, ?, 'RELEASED', ?, ?, NOW())",
                    ).use { st ->
                        st.setObject(1, pagedTplId)
                        st.setString(2, pagedSql)
                        st.setString(3, sha256Hex(pagedSql.toByteArray()))
                        st.setObject(4, ownerId)
                        st.setObject(5, ownerId)
                        st.executeUpdate()
                    }
                val pagedBody =
                    """{"schema_version":1,"name":"$pagedPipeName","display_name":"Paged","description":"Paged DQL","settings":{},""" +
                        """"parameters":{"q":{"type":"STRING","required":false},"start_row":{"type":"INTEGER","required":true},""" +
                        """"fetch_rows":{"type":"INTEGER","required":true}},""" +
                        """"nodes":[{"id":"q","type":"DQL","description":"Read","source":"$dsName",""" +
                        """"template":{"id":"$pagedTplName","version":1},"depends_on":[],"output":{"target":"caller"}}]}"""
                insertReleasedPipeline(db, workspaceId, UUID.randomUUID(), pagedPipeName, pagedBody, ownerId)

                // Released shape StaffRow
                val shapeBody =
                    """{"fields":[{"id":"label","label":"Label","nullable":false,"type":"STRING"}],""" +
                        """"name":"$shapeName","projections":{"editor":["label"],"public":["label"]}}"""
                shapeDigest = sha256Hex(shapeBody.toByteArray())
                val shapeId = UUID.randomUUID()
                db
                    .prepareStatement(
                        "INSERT INTO shapes(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, ?, NULL, 1, 2)",
                    ).use { st ->
                        st.setObject(1, shapeId)
                        st.setObject(2, workspaceId)
                        st.setString(3, shapeName)
                        st.executeUpdate()
                    }
                db
                    .prepareStatement(
                        "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, " +
                            "body_hash, pins_json, requirements_json, created_by, released_at, released_by) " +
                            "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
                    ).use { st ->
                        st.setObject(1, workspaceId)
                        st.setObject(2, shapeId)
                        st.setString(3, shapeBody)
                        st.setString(4, shapeDigest)
                        st.setObject(5, ownerId)
                        st.setObject(6, ownerId)
                        st.executeUpdate()
                    }
                db.prepareStatement("UPDATE shapes SET current_version = 1 WHERE workspace_id = ? AND id = ?").use { st ->
                    st.setObject(1, workspaceId)
                    st.setObject(2, shapeId)
                    st.executeUpdate()
                }
                db.commit()
            }

            return SeededCalibrationSources(
                datasourceName = dsName,
                datasourceIncarnation = incarnationId,
                childPipelineName = childPipeName,
                childPipelineDigest = childDigest,
                parentPipelineName = parentPipeName,
                parentPipelineDigest = parentDigest,
                pagedPipelineName = pagedPipeName,
                shapeName = shapeName,
                shapeDigest = shapeDigest,
                customerDbName = custDbName,
                customerRoRole = custRoRole,
            )
        }

        private fun insertReleasedPipeline(
            db: java.sql.Connection,
            workspaceId: UUID,
            pipelineId: UUID,
            name: String,
            bodyJson: String,
            ownerId: UUID,
        ): String {
            db
                .prepareStatement(
                    "INSERT INTO pipelines(id, name, display_name, description, owner_id, workspace_id, current_version) " +
                        "VALUES (?, ?, ?, '', ?, ?, 1)",
                ).use { st ->
                    st.setObject(1, pipelineId)
                    st.setString(2, name)
                    st.setString(3, name)
                    st.setObject(4, ownerId)
                    st.setObject(5, workspaceId)
                    st.executeUpdate()
                }
            return db
                .prepareStatement(
                    "INSERT INTO pipeline_versions(pipeline_id, version, body_json, body_hash, status, " +
                        "created_by, released_by, released_at) " +
                        "VALUES (?, 1, CAST(? AS jsonb), encode(sha256(convert_to(CAST(? AS jsonb)::text, 'UTF8')), 'hex'), " +
                        "'RELEASED', ?, ?, NOW()) RETURNING body_hash",
                ).use { st ->
                    st.setObject(1, pipelineId)
                    st.setString(2, bodyJson)
                    st.setString(3, bodyJson)
                    st.setObject(4, ownerId)
                    st.setObject(5, ownerId)
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.getString(1)
                    }
                }
        }

        private fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
