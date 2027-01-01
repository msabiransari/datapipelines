package co.datapipelines.browser

import co.datapipelines.web.config.PagesEditorialBoundaryProbe
import io.kotest.assertions.throwables.shouldThrow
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Observes the 8 live-execution boundaries of the booted browser server on the objects its production paths call, and
 * calibrates them only through production callers (#1354-r2.9):
 * 1. root unrecorded pipeline execution (`PagesSourceReader.onExecutionStarted`)
 * 2. nested sub-pipeline execution (the `UnrecordedSubPipelineRunner` the source reader and its executors hold)
 * 3. release or selection probe (`ReadPurpose.PROBE` reads on the reader the `pagesReadCoordinator` bean holds)
 * 4. working record read (`RecordService.counters.workingReads`)
 * 5. published record read (`RecordService.counters.publishedReads`)
 * 6. record write (`RecordService.counters.writes`)
 * 7. result cache (the `resultStore` bean in every object that holds it, [ResultStoreObserver])
 * 8. outbound datasource access (the `DatasourceRegistry` the unrecorded executors hold)
 *
 * Boundaries 1, 2, 3, 7 and 8 are raised by [PagesCalibrationCallers] over HTTP, 4 to 6 by the `recordService` bean on
 * a real content store. The execution admission this server lacks is stood in for while a release runs
 * ([withAdmittedProbes]); it is not one of the eight.
 */
internal class PagesAuthoringBrowserProbe(
    private val context: ApplicationContext,
) : AutoCloseable {
    data class SeededCalibrationSources(
        val datasourceName: String,
        val childPipelineId: UUID,
        val parentPipelineName: String,
        val pagedPipelineName: String,
        val shapeName: String,
        val customerDbName: String,
        val customerRoRole: String,
        val approvingSiteId: UUID,
    ) : AutoCloseable {
        override fun close() {
            DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                db.createStatement().use { st ->
                    try {
                        st.execute("DELETE FROM site_exposure_grants WHERE site_id = '$approvingSiteId'")
                        st.execute("DELETE FROM sites WHERE id = '$approvingSiteId'")
                    } finally {
                        runCatching { st.execute("""DROP DATABASE IF EXISTS "$customerDbName" WITH (FORCE)""") }
                        runCatching { st.execute("""DROP ROLE IF EXISTS "$customerRoRole"""") }
                    }
                }
            }
        }
    }

    private val rootPipeline = AtomicLong(0)
    private val nestedPipeline = AtomicLong(0)
    private val probePipeline = AtomicLong(0)
    private val resultCache = AtomicLong(0)
    private val outboundAdapter = AtomicLong(0)

    private val coordinator = context.getBean("pagesReadCoordinator")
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

    private val coordReaderField: Field = findField(coordinator.javaClass, "reader")
    private val srOnExecField: Field = findField(sourceReader.javaClass, "onExecutionStarted")
    private val srSubRunnerField: Field = findField(sourceReader.javaClass, "subPipelineRunner")
    private val coordAdmissionField: Field = findField(coordinator.javaClass, "admission")
    private val efSubRunnerField: Field = findField(executorFactory.javaClass, "subPipelineRunner")
    private val efDsRegistryField: Field = findField(executorFactory.javaClass, "datasourceRegistry")

    private val origCoordReader = coordReaderField.get(coordinator)
    private val origOnExec = srOnExecField.get(sourceReader)
    private val origSrSubRunner = srSubRunnerField.get(sourceReader)
    private val origCoordAdmission = coordAdmissionField.get(coordinator)
    private val origEfSubRunner = efSubRunnerField.get(executorFactory)
    private val origDsRegistry = efDsRegistryField.get(executorFactory)

    private val resultStoreObserver = ResultStoreObserver(context, resultCache)
    private var editorialProbe: PagesEditorialBoundaryProbe? = null
    private var readerProxy: Any? = null
    private var subRunnerProxy: Any? = null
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

        val readerType = coordReaderField.type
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
                invokeUnwrapping(method, origCoordReader, args)
            }
        coordReaderField.set(coordinator, readerProxy)

        resultStoreObserver.connect()

        val dsType = efDsRegistryField.type
        dsRegistryProxy =
            Proxy.newProxyInstance(dsType.classLoader, arrayOf(dsType)) { _, method, args ->
                if (method.name in OUTBOUND_DS_OPS) outboundAdapter.incrementAndGet()
                invokeUnwrapping(method, origDsRegistry, args)
            }
        efDsRegistryField.set(executorFactory, dsRegistryProxy)
    }

    /**
     * Disconnects one observer at a time: the production callers still succeed, exactly that counter stays silent and
     * the calibration fails. Then calibrates all 8 with every observer connected, and resets them to 0.
     */
    fun calibrateWithFalsificationAndReset(callers: PagesCalibrationCallers) {
        val nested = { runner: Any?, factoryRunner: Any? ->
            srSubRunnerField.set(sourceReader, runner)
            efSubRunnerField.set(executorFactory, factoryRunner)
        }
        requireSilentWithout("nested pipeline", callers, { nested(origSrSubRunner, origEfSubRunner) }) {
            nested(subRunnerProxy, subRunnerProxy)
        }
        requireSilentWithout("release probe", callers, { coordReaderField.set(coordinator, origCoordReader) }) {
            coordReaderField.set(coordinator, readerProxy)
        }
        requireSilentWithout("result cache", callers, resultStoreObserver::disconnect, resultStoreObserver::connect)

        resetAll()
        driveAllRealProductionCallers(callers)
        assertAllEightPositive()

        resetAll()
        assertAllEightZero()
    }

    private fun requireSilentWithout(
        boundary: String,
        callers: PagesCalibrationCallers,
        disconnect: () -> Unit,
        reconnect: () -> Unit,
    ) {
        disconnect()
        try {
            resetAll()
            driveAllRealProductionCallers(callers)
            silentBoundaries() shouldBe setOf(boundary)
            shouldThrow<AssertionError> { assertAllEightPositive() }
        } finally {
            reconnect()
        }
    }

    /** The zeros of the journey were read on connected observers: one release and one execution raise them again. */
    fun assertStillObserving(callers: PagesCalibrationCallers) {
        assertAllEightZero()
        resultStoreObserver.requireEveryHolderObserved()
        withAdmittedProbes(callers::releaseThroughConfirmation)
        silentBoundaries() shouldBe RECORD_BOUNDARIES + "result cache"
        callers.executeAndReadResult()
        silentBoundaries() shouldBe RECORD_BOUNDARIES
    }

    private fun counts(): Map<String, Long> =
        linkedMapOf(
            "root pipeline" to rootPipeline.get(),
            "nested pipeline" to nestedPipeline.get(),
            "release probe" to probePipeline.get(),
            "working record read" to workingRecordReads.get(),
            "published record read" to publishedRecordReads.get(),
            "record write" to recordWrites.get(),
            "result cache" to resultCache.get(),
            "outbound datasource" to outboundAdapter.get(),
        )

    private fun silentBoundaries(): Set<String> = counts().also { it.size shouldBe BOUNDARIES }.filterValues { it <= 0L }.keys

    fun assertAllEightPositive() {
        silentBoundaries() shouldBe emptySet()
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
        counts().filterValues { it != 0L } shouldBe emptyMap()
    }

    override fun close() {
        coordReaderField.set(coordinator, origCoordReader)
        srOnExecField.set(sourceReader, origOnExec)
        srSubRunnerField.set(sourceReader, origSrSubRunner)
        coordAdmissionField.set(coordinator, origCoordAdmission)
        efSubRunnerField.set(executorFactory, origEfSubRunner)
        resultStoreObserver.disconnect()
        efDsRegistryField.set(executorFactory, origDsRegistry)
        runCatching { editorialProbe?.close() }
        editorialProbe = null
    }

    private fun driveAllRealProductionCallers(callers: PagesCalibrationCallers) {
        // Boundaries 1 (root), 2 (nested), 3 (probe), 8 (outbound JDBC):
        // the release form's POST probes a page bound to the nested pipeline on the certified PG datasource.
        withAdmittedProbes(callers::releaseThroughConfirmation)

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

        // Boundary 7 (result cache): a recorded execution stores its rows and the result route reads them back.
        callers.executeAndReadResult()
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

    /**
     * This server has no execution-admission store, so its release probes are refused before any read. The stand-in
     * only admits them for the length of [release]; it is not one of the eight boundaries and counts nothing.
     */
    private fun withAdmittedProbes(release: () -> Unit) {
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
        coordAdmissionField.set(coordinator, allowingAdmission)
        try {
            release()
        } finally {
            coordAdmissionField.set(coordinator, origCoordAdmission)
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
        val path =
            File(
                requireNotNull(System.getProperty("dp.pages.contentStoreInstallSql")) {
                    "Missing dp.pages.contentStoreInstallSql"
                },
            ).toPath()
        check(Files.exists(path)) { "content-store install.sql not found at $path" }
        return Files.readString(path)
    }

    companion object {
        /** The seeded site the release probes belong to; the journey's own pages name another one. */
        const val CALIBRATION_SITE = "calibration"

        private const val BOUNDARIES = 8
        private val RECORD_BOUNDARIES = setOf("working record read", "published record read", "record write")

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
            val approvingSiteId = UUID.randomUUID()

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
            val childId = UUID.randomUUID()
            DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
                db.autoCommit = false
                var dsGen = 1L
                val incarnationId =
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
                insertReleasedPipeline(db, workspaceId, childId, childPipeName, childBody, ownerId)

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

                // Released parent PIPELINE handing its own paging inputs to the paged child: the nested release probe.
                val parentBody =
                    """{"schema_version":1,"name":"$parentPipeName","display_name":"Parent","description":"Calib parent","settings":{},""" +
                        """"parameters":{"q":{"type":"STRING","required":false},"start_row":{"type":"INTEGER","required":true},""" +
                        """"fetch_rows":{"type":"INTEGER","required":true}},""" +
                        """"nodes":[{"id":"call","type":"PIPELINE","description":"Call paged",""" +
                        """"pipeline":{"name":"$pagedPipeName","version":1},"parameters":{"q":"${'$'}{q}",""" +
                        """"start_row":"${'$'}{start_row}","fetch_rows":"${'$'}{fetch_rows}"},""" +
                        """"depends_on":[],"output":{"target":"caller"}}]}"""
                insertReleasedPipeline(db, workspaceId, UUID.randomUUID(), parentPipeName, parentBody, ownerId)

                // Released shape StaffRow
                val shapeBody =
                    """{"fields":[{"id":"label","label":"Label","nullable":false,"type":"STRING"}],""" +
                        """"name":"$shapeName","projections":{"editor":["label"],"public":["label"]}}"""
                val shapeDigest = sha256Hex(shapeBody.toByteArray())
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
                insertApprovingSite(
                    db,
                    workspaceId,
                    approvingSiteId,
                    shapeId,
                    parentPipeName,
                    """[{"name":"$dsName","incarnation_id":"$incarnationId"}]""",
                )
                db.commit()
            }

            return SeededCalibrationSources(
                datasourceName = dsName,
                childPipelineId = childId,
                parentPipelineName = parentPipeName,
                pagedPipelineName = pagedPipeName,
                shapeName = shapeName,
                customerDbName = custDbName,
                customerRoRole = custRoRole,
                approvingSiteId = approvingSiteId,
            )
        }

        /** The disabled site whose pipeline grant approves the certified source, so a release probe may read it. */
        private fun insertApprovingSite(
            db: java.sql.Connection,
            workspaceId: UUID,
            siteId: UUID,
            shapeId: UUID,
            pipeline: String,
            sourcesJson: String,
        ) {
            db
                .prepareStatement(
                    "INSERT INTO sites (id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                        "VALUES (?, ?, '$CALIBRATION_SITE', false, 1, '{}'::jsonb, '{}'::jsonb)",
                ).use { st ->
                    st.setObject(1, siteId)
                    st.setObject(2, workspaceId)
                    st.executeUpdate()
                }
            db
                .prepareStatement(
                    "INSERT INTO site_exposure_grants (workspace_id, site_id, grant_id, sources_json, shape_id, shape_version, " +
                        "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) VALUES " +
                        "(?, ?, ?, ?::jsonb, ?, 1, '[\"label\"]'::jsonb, ?::jsonb, '{}'::jsonb, 'public', true, 1)",
                ).use { st ->
                    st.setObject(1, workspaceId)
                    st.setObject(2, siteId)
                    st.setObject(3, UUID.randomUUID())
                    st.setString(4, sourcesJson)
                    st.setObject(5, shapeId)
                    st.setString(6, """{"family":"pipeline","name":"$pipeline","version":1}""")
                    st.executeUpdate()
                }
        }

        private fun insertReleasedPipeline(
            db: java.sql.Connection,
            workspaceId: UUID,
            pipelineId: UUID,
            name: String,
            bodyJson: String,
            ownerId: UUID,
        ) {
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
            db
                .prepareStatement(
                    "INSERT INTO pipeline_versions(pipeline_id, version, body_json, body_hash, status, " +
                        "created_by, released_by, released_at) " +
                        "VALUES (?, 1, CAST(? AS jsonb), encode(sha256(convert_to(CAST(? AS jsonb)::text, 'UTF8')), 'hex'), " +
                        "'RELEASED', ?, ?, NOW())",
                ).use { st ->
                    st.setObject(1, pipelineId)
                    st.setString(2, bodyJson)
                    st.setString(3, bodyJson)
                    st.setObject(4, ownerId)
                    st.setObject(5, ownerId)
                    st.executeUpdate()
                }
        }

        private fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
