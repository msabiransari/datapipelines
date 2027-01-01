package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.PagesAdmissionAcquireResult
import co.datapipelines.application.pages.PagesAdmissionScope
import co.datapipelines.application.pages.PagesCertificationLookupService
import co.datapipelines.application.pages.PagesExecutionAdmission
import co.datapipelines.application.pages.PagesExecutionAdmissionHandle
import co.datapipelines.application.pages.PagesGraphAdmission
import co.datapipelines.application.pages.PagesReadCoordinator
import co.datapipelines.application.pages.PagesSourceReader
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignAdmission
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.SourceReader
import co.datapipelines.pipeline.PipelineRepository
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Shared fixture rig for P6 (#1352) `PagesSourceReaderIntegrationTest` over the shared
 * `SharedLocalAuthE2eBase` Spring Boot context, real PostgreSQL metadata & customer databases,
 * real SQLite files, real GraalJS/JSONata script pools, and real pipeline/template/design writers.
 */
@Suppress("LargeClass", "LongMethod", "TooManyFunctions")
internal class PagesSourceTestRig(
    val context: ApplicationContext,
    val port: Int,
) {
    val mapper: ObjectMapper = ObjectMapper()
    val dataSource: DataSource = context.getBean("dataSource", DataSource::class.java)
    val jdbc: JdbcTemplate = JdbcTemplate(dataSource)
    val ownerJdbc: JdbcTemplate by lazy {
        JdbcTemplate(
            org.springframework.jdbc.datasource
                .DriverManagerDataSource(
                    SharedE2e.postgres.jdbcUrl,
                    SharedE2e.postgres.username,
                    SharedE2e.postgres.password,
                ).apply { setDriverClassName(SharedE2e.postgres.driverClassName) },
        )
    }
    val graphAdmission: PagesGraphAdmission = context.getBean(PagesGraphAdmission::class.java)
    val stockReader: PagesSourceReader = context.getBean(SourceReader::class.java) as PagesSourceReader
    val stockCoordinator: PagesReadCoordinator = context.getBean(PagesReadCoordinator::class.java)
    val lookupService: PagesCertificationLookupService = context.getBean(PagesCertificationLookupService::class.java)
    val designCompilation: DesignCompilation = context.getBean(DesignCompilation::class.java)
    val designCommands: DesignCommands = context.getBean(DesignCommands::class.java)
    val pageReleaseService: PageReleaseService = context.getBean(PageReleaseService::class.java)
    val designWriter: DesignWriter = context.getBean(DesignWriter::class.java)
    val pipelineRepository: PipelineRepository = context.getBean(PipelineRepository::class.java)

    val workspaceId: UUID = UUID.randomUUID()
    val otherWorkspaceId: UUID = UUID.randomUUID()
    val workspaceName: String = "p6-ws-${workspaceId.toString().take(8)}"
    val otherWorkspaceName: String = "p6-other-${otherWorkspaceId.toString().take(8)}"
    val adminId: UUID = UUID.randomUUID()
    val adminEmail: String = "p6-admin-${adminId.toString().take(8)}@example.invalid"
    lateinit var adminJwt: String
        private set

    lateinit var customerDbName: String
        private set
    lateinit var customerJdbcUrl: String
        private set
    lateinit var customerRoRole: String
        private set
    val customerRoPassword: String = "p6_ro_pw_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    val customerAdminUser: String = SharedE2e.postgres.username
    val customerAdminPassword: String = SharedE2e.postgres.password

    fun initWorkspaceAndCustomerDb() {
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'P6 Sources WS'), (?, ?, 'P6 Other WS')",
            workspaceId,
            workspaceName,
            otherWorkspaceId,
            otherWorkspaceName,
        )
        SharedE2e.insertHumanUser(
            jdbc = jdbc,
            id = adminId,
            email = adminEmail,
            displayName = "P6 Admin",
            provider = "local",
            providerSubject = adminId.toString(),
            isActive = true,
            isAdmin = true,
        )
        jdbc.update(
            "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'workspace_admin'), (?, ?, 'workspace_admin')",
            workspaceId,
            adminId,
            otherWorkspaceId,
            adminId,
        )
        adminJwt = E2eSession.jwt(SharedApp.jwtSecret, adminId.toString(), adminEmail, workspaceName)

        val suffix =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(8)
        customerDbName = "p6_cust_$suffix"
        customerRoRole = "dp_p6_ro_$suffix"
        val adminUrl = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/postgres"
        DriverManager.getConnection(adminUrl, customerAdminUser, customerAdminPassword).use { conn ->
            conn.createStatement().use { st ->
                st.execute("""CREATE ROLE "$customerRoRole" LOGIN PASSWORD '$customerRoPassword' NOSUPERUSER""")
                st.execute("""CREATE DATABASE "$customerDbName" OWNER "$customerAdminUser"""")
            }
        }
        customerJdbcUrl = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/$customerDbName"
        seedCustomerTables()
    }

    private fun seedCustomerTables() {
        withCustomerAdmin { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE public.staff (
                        staff_id INT PRIMARY KEY,
                        display_name TEXT NOT NULL,
                        job_title TEXT NOT NULL,
                        bio TEXT NOT NULL,
                        salary_amount NUMERIC(18, 2) NOT NULL,
                        salary_currency TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO public.staff (staff_id, display_name, job_title, bio, salary_amount, salary_currency) VALUES
                      (1, 'Alice', 'Engineer', 'marker-alpha', 100.50, 'USD'),
                      (2, 'Bob', 'Engineer', 'marker-beta', 200.75, 'USD'),
                      (3, 'Cara', 'Engineer', 'marker-gamma', 300.25, 'USD'),
                      (4, 'Dan', 'Designer', 'marker-delta', 400.00, 'USD'),
                      (5, 'Eve', 'Manager', 'marker-epsilon', 500.10, 'USD')
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE public.empty_orders (
                        order_id INT PRIMARY KEY,
                        title TEXT NOT NULL,
                        amount NUMERIC(18, 2) NOT NULL,
                        currency TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE TABLE public.write_target (id INT PRIMARY KEY, val TEXT NOT NULL)")
                st.execute("""GRANT CONNECT ON DATABASE "$customerDbName" TO "$customerRoRole"""")
                st.execute("""GRANT USAGE ON SCHEMA public TO "$customerRoRole"""")
                st.execute("""GRANT SELECT ON ALL TABLES IN SCHEMA public TO "$customerRoRole"""")
            }
        }
    }

    fun <T> withCustomerAdmin(block: (Connection) -> T): T =
        DriverManager.getConnection(customerJdbcUrl, customerAdminUser, customerAdminPassword).use(block)

    fun session(ws: String = workspaceName): RequestSpecification = given().port(port).asSession(adminJwt).header("X-DP-Workspace", ws)

    fun registerDatasource(
        name: String,
        dialect: String = "POSTGRES",
        jdbcUrl: String = customerJdbcUrl,
        username: String? = customerRoRole,
        secret: String? = customerRoPassword,
        isReadonly: Boolean = true,
        credentialKind: String = "password",
        hikari: Map<String, Any>? = null,
    ): DatasourceFact {
        val credential =
            if (credentialKind == "none") {
                mapOf("kind" to "none")
            } else {
                linkedMapOf<String, Any?>("kind" to credentialKind).apply {
                    if (username != null) put("username", username)
                    if (secret != null) put("secret", secret)
                }
            }
        val body =
            linkedMapOf<String, Any?>(
                "name" to name,
                "display_name" to "P6 $name",
                "dialect" to dialect,
                "jdbc_url" to jdbcUrl,
                "is_readonly" to isReadonly,
                "credential" to credential,
            )
        if (hikari != null) body["properties"] = mapOf("hikari" to hikari)
        val resp =
            session()
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(body))
                .post("/api/v1/datasources")
                .thenReturn()
        withClue("register datasource $name: ${resp.asString()}") { resp.statusCode() shouldBe 201 }
        return datasourceFact(name)
    }

    fun datasourceFact(name: String): DatasourceFact =
        jdbc.queryForObject(
            "SELECT incarnation_id, generation FROM public.datasources WHERE name = ? AND is_deleted = FALSE",
            { rs, _ -> DatasourceFact(name, rs.getObject("incarnation_id", UUID::class.java), rs.getLong("generation")) },
            name,
        )

    fun certify(
        fact: DatasourceFact,
        evidenceRef: String? = "p6-test-cert",
    ) {
        ownerJdbc.update(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) " +
                "VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            fact.incarnationId,
            fact.generation,
            evidenceRef,
        )
    }

    fun withdrawCertification(fact: DatasourceFact) {
        ownerJdbc.update(
            "DELETE FROM public.pages_source_certifications WHERE incarnation_id = ? AND generation = ?",
            fact.incarnationId,
            fact.generation,
        )
    }

    fun normPath(raw: String): String = if ('/' in raw) raw else "p6/$raw"

    fun createAndReleaseSqlTemplate(
        id: String,
        sql: String,
        dialect: String = "POSTGRES",
    ): String {
        val fullId = normPath(id)
        val payload =
            mapOf(
                "id" to fullId,
                "display_name" to fullId,
                "description" to "P6 SQL $fullId",
                "type" to "sql",
                "dialect" to dialect,
                "body" to sql,
            )
        val created =
            session()
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(payload))
                .post("/api/v1/templates")
                .thenReturn()
        withClue("create SQL template $fullId: ${created.asString()}") { created.statusCode() shouldBe 201 }
        val hash = created.jsonPath().getString("data.body_hash")
        val released =
            session()
                .header("If-Match", hash)
                .contentType(ContentType.JSON)
                .body("""{"name":"$fullId"}""")
                .post("/api/v1/templates/release")
                .thenReturn()
        withClue("release SQL template $fullId: ${released.asString()}") { released.statusCode() shouldBe 200 }
        return released.jsonPath().getString("data.body_hash")
    }

    @Suppress("LongParameterList")
    fun createAndReleaseScriptTemplate(
        id: String,
        type: String,
        body: String,
        contract: Map<String, Any?>,
        tests: List<Map<String, Any?>>,
    ): String {
        val fullId = normPath(id)
        val payload =
            mapOf(
                "id" to fullId,
                "display_name" to fullId,
                "description" to "P6 SCRIPT $fullId",
                "type" to type,
                "body" to body,
                "contract" to contract,
                "invariants" to emptyList<Any>(),
                "tests" to tests,
            )
        val created =
            session()
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(payload))
                .post("/api/v1/templates")
                .thenReturn()
        withClue("create SCRIPT template $fullId: ${created.asString()}") { created.statusCode() shouldBe 201 }
        val hash = created.jsonPath().getString("data.body_hash")
        val released =
            session()
                .header("If-Match", hash)
                .contentType(ContentType.JSON)
                .body("""{"name":"$fullId"}""")
                .post("/api/v1/templates/release")
                .thenReturn()
        withClue("release SCRIPT template $fullId: ${released.asString()}") { released.statusCode() shouldBe 200 }
        return released.jsonPath().getString("data.body_hash")
    }

    fun createAndReleasePipeline(
        name: String,
        parameters: Map<String, Any?> = emptyMap(),
        nodes: List<Map<String, Any?>>,
        requestBody: Map<String, Any?>? = null,
    ): ReleasedPipelineInfo {
        val fullName = normPath(name)
        val normalizedNodes =
            nodes.map { n ->
                n.toMutableMap().apply {
                    @Suppress("UNCHECKED_CAST")
                    (this["template"] as? Map<String, Any?>)?.let { tpl ->
                        val tid = tpl["id"] as? String
                        if (tid != null) this["template"] = tpl + ("id" to normPath(tid))
                    }
                    @Suppress("UNCHECKED_CAST")
                    (this["pipeline"] as? Map<String, Any?>)?.let { p ->
                        val pname = p["name"] as? String
                        if (pname != null) this["pipeline"] = p + ("name" to normPath(pname))
                    }
                }
            }
        val doc =
            linkedMapOf<String, Any?>(
                "schema_version" to 1,
                "name" to fullName,
                "display_name" to "P6 $fullName",
                "description" to "P6 pipeline $fullName",
                "parameters" to parameters,
                "nodes" to normalizedNodes,
            )
        if (requestBody != null) doc["request_body"] = requestBody
        val created =
            session()
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(doc))
                .post("/api/v1/pipelines")
                .thenReturn()
        withClue("create pipeline $fullName: ${created.asString()}") { created.statusCode() shouldBe 201 }
        val id = UUID.fromString(created.jsonPath().getString("data.id"))
        val draftHash = created.jsonPath().getString("data.body_hash")
        val released = session().header("If-Match", draftHash).post("/api/v1/pipelines/$id/release").thenReturn()
        withClue("release pipeline $fullName: ${released.asString()}") { released.statusCode() shouldBe 200 }
        return ReleasedPipelineInfo(id, fullName, version = 1, bodyHash = released.jsonPath().getString("data.body_hash"))
    }

    fun recordCallerOutputJson(
        pipelineId: UUID,
        version: Int,
        callerOutputJson: String?,
    ) {
        jdbc.update(
            "UPDATE public.pipeline_versions SET caller_output_json = ?::jsonb WHERE pipeline_id = ? AND version = ?",
            callerOutputJson,
            pipelineId,
            version,
        )
    }

    fun compileWith(
        body: ByteArray,
        operation: DesignOperation = DesignOperation.VALIDATE,
        origin: BodyOrigin = BodyOrigin.SUBMITTED,
        reader: SourceReader = stockReader,
        presentation: PagesPresentation = PagesPresentations.productionDefault("USD"),
        wsId: UUID = workspaceId,
    ): CompileResult {
        val address = DesignAddress(wsId, DesignKind.PAGE, UUID.randomUUID())
        val customComp =
            DesignCompilation(
                compiler =
                    co.datapipelines.pages.Pages
                        .compiler(),
                pipelines = pipelineRepository,
                reader = reader,
                limits = co.datapipelines.pages.DesignLimits(),
                presentation = presentation,
            )
        return dataSource.connection.use { conn ->
            customComp.compile(conn, address, operation, origin, body)
        }
    }

    fun saveAndReleaseShape(
        shapeJson: ByteArray,
        wsId: UUID = workspaceId,
    ): DesignAddress {
        val addr = DesignAddress(wsId, DesignKind.SHAPE, UUID.randomUUID())
        val admission = permissiveDesignAdmission()
        val head =
            designWriter.locked(addr) { db ->
                val comp = designCompilation.compile(db, addr, DesignOperation.SAVE, BodyOrigin.SUBMITTED, shapeJson)
                val compiled = comp as CompileResult.Compiled
                val repo = PostgresDesignRepository(db, admission, authoring = true)
                val saved = repo.saveDraft(addr, compiled, null, adminId)
                repo.transition(
                    addr,
                    co.datapipelines.pages.ExpectedDesign(1, compiled.design.digest, saved.revision),
                    DesignTransition.RELEASE,
                    adminId,
                )
            }
        head.currentVersion shouldBe 1
        return addr
    }

    fun savePageDraft(
        pageJson: ByteArray,
        wsId: UUID = workspaceId,
        compilation: DesignCompilation = designCompilation,
    ): Triple<DesignAddress, co.datapipelines.pages.DesignHead, String> {
        val addr = DesignAddress(wsId, DesignKind.PAGE, UUID.randomUUID())
        val commands = customDesignCommands(compilation)
        val saved = commands.save(DesignEdit(addr, adminId, expectedDigest = null), pageJson)
        val digest =
            designWriter.locked(addr) { db ->
                PostgresDesignRepository(db, permissiveDesignAdmission(), authoring = true).find(addr, 1)!!.digest
            }
        return Triple(addr, saved, digest)
    }

    fun readPageCurrentVersion(addr: DesignAddress): Int? =
        designWriter
            .locked(addr) { db ->
                java.util.Optional.ofNullable(
                    PostgresDesignRepository(db, permissiveDesignAdmission(), authoring = true).find(addr, 1)?.head?.currentVersion,
                )
            }.orElse(null)

    data class PagePersistedState(
        val revision: Long,
        val currentVersion: Int?,
        val digest: String,
        val status: String,
    )

    fun readPageState(addr: DesignAddress): PagePersistedState =
        designWriter.locked(addr) { db ->
            val v = checkNotNull(PostgresDesignRepository(db, permissiveDesignAdmission(), authoring = true).find(addr, 1))
            PagePersistedState(
                revision = v.head.revision,
                currentVersion = v.head.currentVersion,
                digest = v.digest,
                status = v.status.name,
            )
        }

    fun customDesignCommands(compilation: DesignCompilation = designCompilation): DesignCommands =
        DesignCommands(
            writer = designWriter,
            compilation = compilation,
            admission = permissiveDesignAdmission(),
            authoring = true,
            selection =
                co.datapipelines.pages.ProtectedSelectionPort {
                    co.datapipelines.pages.SelectionDecision.Allowed
                },
            contentStores = null,
        )

    fun permissiveAdmission(
        onAcquire: ((PagesAdmissionScope) -> Unit)? = null,
        isCurrent: () -> Boolean = { true },
    ): PagesExecutionAdmission =
        PagesExecutionAdmission { scope ->
            onAcquire?.invoke(scope)
            val id = "adm-${UUID.randomUUID().toString().take(8)}"
            PagesAdmissionAcquireResult.Admitted(
                object : PagesExecutionAdmissionHandle {
                    override val admissionId: String = id
                    override val deadlineNanos: Long = scope.deadlineNanos

                    override fun isCurrent(): Boolean = isCurrent()

                    override fun close() = Unit
                },
            )
        }

    fun confirmedFullAdmission(): PagesExecutionAdmission = PagesExecutionAdmission { PagesAdmissionAcquireResult.ConfirmedFull }

    fun countHistoryAndRedis(): HistoryCounts {
        val execs = jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
        val events = jdbc.queryForObject("SELECT COUNT(*) FROM public.execution_events", Long::class.java) ?: 0L
        val redisKeys = redisKeyCount()
        return HistoryCounts(execs, events, redisKeys)
    }

    private fun redisKeyCount(): Long =
        runCatching {
            val host = SharedE2e.redis.host
            val port = SharedE2e.redis.firstMappedPort
            Socket(host, port).use { sock ->
                sock.soTimeout = 1000
                sock.getOutputStream().write("*1\r\n\$6\r\nDBSIZE\r\n".toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
                val line = sock.getInputStream().bufferedReader().readLine() ?: ":0"
                line.removePrefix(":").toLongOrNull() ?: 0L
            }
        }.getOrDefault(0L)

    /** Builds an isolated `PagesSourceReader` backed by a real `ScriptEvaluationPool(size, queue)` with engine timeline observer. */
    fun isolatedScriptPoolHarness(
        size: Int,
        queue: Int,
        abandonGrace: Duration = Duration.ofMillis(200),
        admission: PagesExecutionAdmission = permissiveAdmission(),
        nanoClock: () -> Long = System::nanoTime,
    ): IsolatedScriptHarness {
        val poolCls = Class.forName("co.datapipelines.scripting.ScriptEvaluationPool")
        val clockCls = Class.forName("co.datapipelines.scripting.ScriptClock")
        val sysClock = clockCls.getField("Companion").get(null).let { c -> c.javaClass.getMethod("getSYSTEM").invoke(c) }
        val pool =
            poolCls
                .getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Duration::class.java, clockCls)
                .newInstance(size, queue, abandonGrace, sysClock)

        val springFactory = context.getBean(co.datapipelines.web.config.PagesUnrecordedExecutorFactory::class.java)
        val scriptSupportField = springFactory.javaClass.getDeclaredField("scriptSupport").apply { isAccessible = true }
        val baseScriptSupport = scriptSupportField.get(springFactory)
        val observer = ScriptTimelineObserver()
        val engineInterface = Class.forName("co.datapipelines.scripting.ScriptEngine")
        val fields =
            baseScriptSupport.javaClass.declaredFields.filter {
                !java.lang.reflect.Modifier
                    .isStatic(it.modifiers)
            }
        val ctor = baseScriptSupport.javaClass.declaredConstructors.first { it.parameterCount == fields.size }
        val args =
            fields.map { f ->
                f.isAccessible = true
                when (f.name) {
                    "pool" -> pool
                    "engines" -> wrapEngines(f.get(baseScriptSupport) as Map<*, *>, engineInterface, observer)
                    else -> f.get(baseScriptSupport)
                }
            }
        val customScriptSupport = ctor.newInstance(*args.toTypedArray())

        val facFields =
            springFactory.javaClass.declaredFields.filter {
                !java.lang.reflect.Modifier
                    .isStatic(it.modifiers) && it.name != "subPipelineRunner"
            }
        val facArgs =
            facFields.map { f ->
                f.isAccessible = true
                if (f.name == "scriptSupport") customScriptSupport else f.get(springFactory)
            }
        val facCtor = springFactory.javaClass.constructors.first()
        val customFactory = facCtor.newInstance(*facArgs.toTypedArray()) as co.datapipelines.web.config.PagesUnrecordedExecutorFactory

        val dsReg =
            PagesSourceReader::class.java
                .getDeclaredField("datasourceRegistry")
                .apply { isAccessible = true }
                .get(stockReader)
        val readerCtor = PagesSourceReader::class.java.constructors.first { it.parameterCount == 7 }
        val execMethod = customFactory.javaClass.getMethod("executorFor", UUID::class.java)
        val subRunner = customFactory.javaClass.getMethod("getSubPipelineRunner").invoke(customFactory)
        val execFn: (UUID) -> Any = { ws -> execMethod.invoke(customFactory, ws) }
        val reader =
            readerCtor.newInstance(
                graphAdmission,
                execFn,
                subRunner,
                admission,
                nanoClock,
                null,
                dsReg,
            ) as PagesSourceReader
        return IsolatedScriptHarness(pool, reader, observer)
    }

    private fun wrapEngines(
        rawEngines: Map<*, *>,
        engineInterface: Class<*>,
        observer: ScriptTimelineObserver,
    ): Map<Any?, Any?> =
        rawEngines.mapValues { (_, engine) ->
            java.lang.reflect.Proxy.newProxyInstance(
                engineInterface.classLoader,
                arrayOf(engineInterface),
            ) { _, method, methodArgs ->
                if (method.name == "evaluate") {
                    observer.engineStarts.incrementAndGet()
                    observer.lastEngineStartNanos.set(System.nanoTime())
                    try {
                        method.invoke(engine, *(methodArgs ?: emptyArray()))
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException
                    } finally {
                        observer.lastWorkerEndNanos.set(System.nanoTime())
                    }
                } else {
                    try {
                        method.invoke(engine, *(methodArgs ?: emptyArray()))
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException
                    }
                }
            }
        }

    class ScriptTimelineObserver {
        val engineStarts: AtomicInteger = AtomicInteger(0)
        val lastEngineStartNanos: java.util.concurrent.atomic.AtomicLong =
            java.util.concurrent.atomic
                .AtomicLong(0L)
        val lastWorkerEndNanos: java.util.concurrent.atomic.AtomicLong =
            java.util.concurrent.atomic
                .AtomicLong(0L)

        fun reset() {
            engineStarts.set(0)
            lastEngineStartNanos.set(0L)
            lastWorkerEndNanos.set(0L)
        }
    }

    private fun permissiveDesignAdmission(): DesignAdmission =
        object : DesignAdmission {
            override fun save(
                address: DesignAddress,
                candidate: CompileResult.Compiled,
            ) = Unit

            override fun change(
                version: DesignVersion,
                operation: DesignTransition,
                currentAfter: Int?,
            ) = Unit
        }

    data class DatasourceFact(
        val name: String,
        val incarnationId: UUID,
        val generation: Long,
    )

    data class ReleasedPipelineInfo(
        val id: UUID,
        val name: String,
        val version: Int,
        val bodyHash: String,
    )

    data class HistoryCounts(
        val executions: Long,
        val events: Long,
        val redisKeys: Long,
    )

    class IsolatedScriptHarness(
        private val pool: Any,
        val reader: PagesSourceReader,
        val observer: ScriptTimelineObserver,
    ) {
        private val bg = Executors.newCachedThreadPool()

        /** Occupies one running slot on the real `ScriptEvaluationPool` until [releaseLatch] counts down. */
        fun occupySlotAtBarrier(
            enteredLatch: CountDownLatch,
            releaseLatch: CountDownLatch,
            holdMs: Long = 5000L,
        ): Future<Unit> =
            bg.submit<Unit> {
                val limitsKCls = Class.forName("co.datapipelines.scripting.EvaluationLimits").kotlin
                val ctor = limitsKCls.constructors.maxBy { it.parameters.size }
                val limits =
                    ctor.callBy(
                        mapOf(
                            ctor.parameters.first { it.name == "wallClock" } to Duration.ofMillis(holdMs),
                            ctor.parameters.first { it.name == "maxDepth" } to 16,
                        ),
                    )
                val runMethod =
                    pool.javaClass.methods.first { it.name == "run" && it.parameterCount == 3 }
                val work: () -> Any = {
                    enteredLatch.countDown()
                    releaseLatch.await()
                    "held-done"
                }
                runMethod.invoke(pool, limits, "p6-barrier-slot", work)
            }

        fun shutdown() {
            bg.shutdownNow()
        }
    }

    class FileRootHarness(
        val reader: PagesSourceReader,
        val registry: Any,
        val registerSqlite: (name: String, jdbcUrl: String, isReadonly: Boolean, propertiesJson: String) -> DatasourceFact,
    ) {
        fun stockQueryMarker(
            dsName: String,
            sql: String,
        ): String {
            val getMethod = registry.javaClass.methods.first { it.name == "get" && it.parameterCount == 1 }
            val ds = checkNotNull(getMethod.invoke(registry, dsName)) { "Datasource $dsName not found in stock registry" }
            val poolForMethod = registry.javaClass.methods.first { it.name == "poolFor" && it.parameterCount == 1 }
            val pool = poolForMethod.invoke(registry, ds)
            val leaseMethod = pool.javaClass.methods.first { it.name == "leaseConnection" && it.parameterCount == 0 }
            val conn = leaseMethod.invoke(pool) as Connection
            return conn.use { c ->
                c.createStatement().use { st ->
                    st.executeQuery(sql).use { rs ->
                        rs.next() shouldBe true
                        rs.getString(1)
                    }
                }
            }
        }

        fun shutdown() {
            runCatching {
                registry.javaClass.methods
                    .firstOrNull { it.name == "shutdown" }
                    ?.invoke(registry)
            }
        }
    }

    /**
     * Registers a file-backed `SQLITE` datasource directly in `datasources` + `datasource_workspaces`
     * and builds an isolated [PagesSourceReader] + stock [DefaultDatasourceRegistry] allowing [allowedRoot].
     */
    fun isolatedFileRootHarness(
        allowedRoot: java.nio.file.Path,
        admission: PagesExecutionAdmission = permissiveAdmission(),
    ): FileRootHarness {
        val springFactory = context.getBean(co.datapipelines.web.config.PagesUnrecordedExecutorFactory::class.java)
        val dsRegField = springFactory.javaClass.getDeclaredField("datasourceRegistry").apply { isAccessible = true }
        val baseRegistry = dsRegField.get(springFactory)

        val repoField = baseRegistry.javaClass.getDeclaredField("repository").apply { isAccessible = true }
        val encField = baseRegistry.javaClass.getDeclaredField("encryptor").apply { isAccessible = true }
        val defaultRegKClass = Class.forName("co.datapipelines.datasources.DefaultDatasourceRegistry").kotlin
        val primaryCtor = defaultRegKClass.constructors.maxBy { it.parameters.size }
        val fileRoots =
            Class
                .forName("co.datapipelines.datasources.DatasourceFileRoots")
                .getConstructor(List::class.java)
                .newInstance(listOf(allowedRoot))
        val customReg =
            primaryCtor.callBy(
                mapOf(
                    primaryCtor.parameters.first { it.name == "repository" } to repoField.get(baseRegistry),
                    primaryCtor.parameters.first { it.name == "encryptor" } to encField.get(baseRegistry),
                    primaryCtor.parameters.first { it.name == "fileRoots" } to fileRoots,
                ),
            )
        val facArgs =
            springFactory.javaClass.declaredFields
                .filter {
                    !java.lang.reflect.Modifier
                        .isStatic(it.modifiers) && it.name != "subPipelineRunner"
                }.map { f ->
                    f.isAccessible = true
                    if (f.name == "datasourceRegistry") customReg else f.get(springFactory)
                }
        val customFactory =
            springFactory.javaClass.constructors
                .first()
                .newInstance(*facArgs.toTypedArray()) as co.datapipelines.web.config.PagesUnrecordedExecutorFactory
        val execMethod = customFactory.javaClass.getMethod("executorFor", UUID::class.java)
        val subRunner = customFactory.javaClass.getMethod("getSubPipelineRunner").invoke(customFactory)
        val execFn: (UUID) -> Any = { ws -> execMethod.invoke(customFactory, ws) }
        val reader =
            PagesSourceReader::class.java.constructors.first { it.parameterCount == 7 }.newInstance(
                graphAdmission,
                execFn,
                subRunner,
                admission,
                System::nanoTime,
                null,
                customReg,
            ) as PagesSourceReader
        return FileRootHarness(reader, customReg, ::registerSqliteDatasource)
    }

    private fun registerSqliteDatasource(
        name: String,
        jdbcUrl: String,
        isReadonly: Boolean,
        propertiesJson: String = "{}",
    ): DatasourceFact {
        val inc = UUID.randomUUID()
        ownerJdbc.update(
            """
            INSERT INTO public.datasources
              (name, display_name, dialect, jdbc_url, username, credential_encrypted,
               properties_json, is_readonly, owner_workspace_id, created_by, credential_kind, incarnation_id, generation)
            VALUES (?, ?, 'SQLITE', ?, NULL, NULL, ?::jsonb, ?, ?, ?, 'none', ?, 1)
            """.trimIndent(),
            name,
            "P6 $name",
            jdbcUrl,
            propertiesJson,
            isReadonly,
            workspaceId,
            adminId,
            inc,
        )
        ownerJdbc.update(
            "INSERT INTO public.datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES (?, ?, ?)",
            name,
            workspaceId,
            adminId,
        )
        return datasourceFact(name)
    }

    /** Independent application-instance replica over a given metadata [DataSource] (with optional lease intercept). */
    class IsolatedReplica(
        val registry: Any,
        val reader: PagesSourceReader,
        val coordinator: PagesReadCoordinator,
        val lookupService: PagesCertificationLookupService,
        val customerAcquireAttempts: AtomicInteger,
        val shutdownFn: () -> Unit,
    ) : AutoCloseable {
        override fun close() = shutdownFn()
    }

    fun isolatedReplica(
        metadataDataSource: DataSource = dataSource,
        admission: PagesExecutionAdmission = permissiveAdmission(),
        onBeforeCertifiedAcquire: ((name: String) -> Unit)? = null,
    ): IsolatedReplica {
        val springFactory = context.getBean(co.datapipelines.web.config.PagesUnrecordedExecutorFactory::class.java)
        val dsRegField = springFactory.javaClass.getDeclaredField("datasourceRegistry").apply { isAccessible = true }
        val baseRegistry = dsRegField.get(springFactory)
        val encField = baseRegistry.javaClass.getDeclaredField("encryptor").apply { isAccessible = true }
        val namedJdbc =
            org.springframework.jdbc.core.namedparam
                .NamedParameterJdbcTemplate(metadataDataSource)
        val repoKClass = Class.forName("co.datapipelines.datasources.DatasourceRepository").kotlin
        val repoCtor = repoKClass.constructors.maxBy { it.parameters.size }
        val dsRepo = repoCtor.callBy(mapOf(repoCtor.parameters.first { it.name == "jdbc" } to namedJdbc))
        val defaultRegKClass = Class.forName("co.datapipelines.datasources.DefaultDatasourceRegistry").kotlin
        val primaryCtor = defaultRegKClass.constructors.maxBy { it.parameters.size }
        val rawReg =
            primaryCtor.callBy(
                mapOf(
                    primaryCtor.parameters.first { it.name == "repository" } to dsRepo,
                    primaryCtor.parameters.first { it.name == "encryptor" } to encField.get(baseRegistry),
                ),
            )
        val acquireAttempts = AtomicInteger(0)
        val regInterface = Class.forName("co.datapipelines.datasources.DatasourceRegistry")
        val wrappedReg =
            java.lang.reflect.Proxy.newProxyInstance(
                regInterface.classLoader,
                arrayOf(regInterface),
            ) { _, method, args ->
                if (method.name == "acquireCertifiedConnection") {
                    val dsName = args?.firstOrNull() as? String ?: ""
                    onBeforeCertifiedAcquire?.invoke(dsName)
                    val res =
                        try {
                            method.invoke(rawReg, *(args ?: emptyArray()))
                        } catch (ite: java.lang.reflect.InvocationTargetException) {
                            throw ite.targetException
                        }
                    if (res != null && res.javaClass.simpleName == "Leased") {
                        acquireAttempts.incrementAndGet()
                    }
                    res
                } else {
                    try {
                        method.invoke(rawReg, *(args ?: emptyArray()))
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException
                    }
                }
            }
        val facArgs =
            springFactory.javaClass.declaredFields
                .filter {
                    !java.lang.reflect.Modifier
                        .isStatic(it.modifiers) && it.name != "subPipelineRunner"
                }.map { f ->
                    f.isAccessible = true
                    if (f.name == "datasourceRegistry") wrappedReg else f.get(springFactory)
                }
        val customFactory =
            springFactory.javaClass.constructors
                .first()
                .newInstance(*facArgs.toTypedArray()) as co.datapipelines.web.config.PagesUnrecordedExecutorFactory
        val gaCtor = PagesGraphAdmission::class.java.constructors.first { it.parameterCount == 9 }
        val allowDraftFn: () -> Boolean = { false }
        val ga =
            gaCtor.newInstance(
                pipelineRepository,
                context.getBean(Class.forName("co.datapipelines.templates.TemplateRepository")),
                dsRepo,
                context.getBean(co.datapipelines.pipeline.TemplateDryRenderer::class.java),
                context.getBean(co.datapipelines.application.endpoints.ReadOnlyPipelineRule::class.java),
                5,
                allowDraftFn,
                co.datapipelines.pipeline.PipelineDeserializer(),
                null,
            ) as PagesGraphAdmission
        val execMethod = customFactory.javaClass.getMethod("executorFor", UUID::class.java)
        val subRunner = customFactory.javaClass.getMethod("getSubPipelineRunner").invoke(customFactory)
        val execFn: (UUID) -> Any = { ws -> execMethod.invoke(customFactory, ws) }
        val reader =
            PagesSourceReader::class.java.constructors.first { it.parameterCount == 7 }.newInstance(
                ga,
                execFn,
                subRunner,
                admission,
                System::nanoTime,
                null,
                wrappedReg,
            ) as PagesSourceReader
        val coordinator = PagesReadCoordinator(reader, admission, graphAdmission = ga)
        val lookupCtor = PagesCertificationLookupService::class.java.constructors.first { it.parameterCount == 2 }
        val lookup = lookupCtor.newInstance(wrappedReg, System::nanoTime) as PagesCertificationLookupService
        return IsolatedReplica(rawReg, reader, coordinator, lookup, acquireAttempts) {
            runCatching {
                rawReg.javaClass.methods
                    .firstOrNull { it.name == "shutdown" }
                    ?.invoke(rawReg)
            }
        }
    }

    class LocalTcpForwarder(
        private val targetHost: String,
        private val targetPort: Int,
    ) {
        @Volatile
        private var server: ServerSocket = bindSocket(0)
        private val running = AtomicBoolean(true)
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port: Int = server.localPort

        init {
            startAcceptLoop()
        }

        private fun bindSocket(bindPort: Int): ServerSocket =
            ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), bindPort), 16)
            }

        private fun startAcceptLoop() {
            val currentServer = server
            Thread(
                {
                    while (running.get() && !currentServer.isClosed) {
                        val client = runCatching { currentServer.accept() }.getOrNull() ?: break
                        val upstream = runCatching { Socket(targetHost, targetPort) }.getOrNull()
                        if (upstream == null) {
                            runCatching { client.close() }
                        } else {
                            sockets.add(client)
                            sockets.add(upstream)
                            pipe(client, upstream)
                            pipe(upstream, client)
                        }
                    }
                },
                "p6-it-proxy-$port",
            ).apply { isDaemon = true }.start()
        }

        private fun pipe(
            from: Socket,
            to: Socket,
        ) {
            Thread(
                {
                    runCatching { from.getInputStream().copyTo(to.getOutputStream()) }
                    runCatching { from.close() }
                    runCatching { to.close() }
                },
                "p6-it-pipe",
            ).apply { isDaemon = true }.start()
        }

        fun stop() {
            running.set(false)
            runCatching { server.close() }
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }

        fun restart() {
            if (running.get() && !server.isClosed) return
            server = bindSocket(port)
            running.set(true)
            startAcceptLoop()
        }
    }

    companion object {
        val COUNTER: AtomicInteger = AtomicInteger(0)

        val STAFF_SUMMARY_SHAPE: ByteArray =
            """
            {"name":"StaffSummary","fields":[
              {"id":"name","label":"Name","type":"STRING","nullable":false},
              {"id":"title","label":"Title","type":"STRING","nullable":false}],
             "projections":{"public":["name","title"],"editor":["name","title"]}}
            """.trimIndent().toByteArray(Charsets.UTF_8)

        val LOCAL_MONEY_SHAPE: ByteArray =
            """
            {"name":"LocalMoneySummary","fields":[
              {"id":"name","label":"Name","type":"STRING","nullable":false},
              {"id":"salary","label":"Salary","type":"BIGDECIMAL","nullable":false,"display":{"money":"local"},"display_scale":2}],
             "projections":{"public":["name","salary"],"editor":["name","salary"]}}
            """.trimIndent().toByteArray(Charsets.UTF_8)

        val FIXED_MONEY_SHAPE: ByteArray =
            """
            {"name":"FixedMoneySummary","fields":[
              {"id":"name","label":"Name","type":"STRING","nullable":false},
              {"id":"salary","label":"Salary","type":"BIGDECIMAL","nullable":false,"display":{"fixed":"USD"},"display_scale":2}],
             "projections":{"public":["name","salary"],"editor":["name","salary"]}}
            """.trimIndent().toByteArray(Charsets.UTF_8)

        val ROW_CURRENCY_MONEY_SHAPE: ByteArray =
            """
            {"name":"RowMoneySummary","fields":[
              {"id":"name","label":"Name","type":"STRING","nullable":false},
              {"id":"salary","label":"Salary","type":"BIGDECIMAL","nullable":false,"display":{"row":"currency_code"},"display_scale":2},
              {"id":"currency_code","label":"Currency","type":"STRING","nullable":false}],
             "projections":{"public":["name","salary","currency_code"],"editor":["name","salary","currency_code"]}}
            """.trimIndent().toByteArray(Charsets.UTF_8)

        fun staticPageJson(route: String = "/about"): ByteArray =
            """
            {"name":"About","site":"community","route":"$route","title":"About",
             "metadata":{"description":"About","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent().toByteArray(Charsets.UTF_8)

        @Suppress("LongParameterList")
        fun directoryPageJson(
            pipelineName: String,
            pipelineVersion: Int = 1,
            shapeRef: String = "StaffSummary@1/public",
            pageSize: Int = 2,
            route: String = "/directory",
            optionalPrimary: Boolean = false,
            pageable: Boolean = true,
            cardinality: String = "many",
            secondComponentSameBinding: Boolean = false,
            extraBinding: Pair<String, String>? = null,
            extraBindingOptional: Boolean = false,
            extraBindingPageable: Boolean = false,
            moneyKind: String? = null,
            nameSuffix: String = "",
        ): ByteArray {
            val columns =
                if (moneyKind != null) {
                    """[{"field":"name","label":"Name"},{"field":"salary","label":"Salary"}]"""
                } else {
                    """[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]"""
                }
            val fieldsMap =
                when (moneyKind) {
                    "local", "fixed" -> """{"name":"display_name","salary":"salary_amount"}"""
                    "row" -> """{"name":"display_name","salary":"salary_amount","currency_code":"salary_currency"}"""
                    else -> """{"name":"display_name","title":"job_title"}"""
                }
            val pagingBlock = pagingJson(pageable, pageSize)
            val slots = directorySlots(columns, secondComponentSameBinding, extraBinding)
            val extraBindJson =
                extraBindingJson(extraBinding, pipelineVersion, extraBindingOptional, extraBindingPageable, pageSize)
            val paramsBlock =
                if (pageable) {
                    """{"title_filter":{"from":"query","type":"STRING","label":"Job title",""" +
                        """"nullable":true,"choices":["Engineer","Designer","Manager"]}}"""
                } else {
                    "{}"
                }
            val inputsBlock = if (pageable) """{"job":{"parameter":"title_filter"}}""" else "{}"
            return """
                {
                  "name":"Directory$nameSuffix",
                  "site":"community",
                  "route":"$route",
                  "title":"Staff Directory",
                  "metadata":{"description":"Staff","index":true},
                  "layout":"single-column@1",
                  "theme":{"preset":"light"},
                  "access_policy":"public-directory",
                  "slots":{"main":[${slots.joinToString(",")}]},
                  "parameters":$paramsBlock,
                  "bindings":{
                    "people":{
                      "pipeline":"$pipelineName@$pipelineVersion",
                      "shape":"$shapeRef",
                      "cardinality":"$cardinality",
                      "required":${!optionalPrimary},
                      "inputs":$inputsBlock,
                      "fields":$fieldsMap
                      $pagingBlock
                    }
                    $extraBindJson
                  }
                }
                """.trimIndent().toByteArray(Charsets.UTF_8)
        }

        private fun pagingJson(
            pageable: Boolean,
            pageSize: Int,
        ): String =
            if (pageable) {
                ""","paging":{"size":$pageSize,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}"""
            } else {
                ""
            }

        private fun directorySlots(
            columns: String,
            secondComponentSameBinding: Boolean,
            extraBinding: Pair<String, String>?,
        ): List<String> {
            val slots =
                mutableListOf(
                    """{"id":"staff","component":"table@1","binding":"people","props":{"caption":"Staff","columns":$columns}}""",
                )
            if (secondComponentSameBinding) {
                slots.add(
                    """{"id":"staff_dup","component":"table@1","binding":"people","props":{"caption":"Staff 2","columns":$columns}}""",
                )
            }
            if (extraBinding != null) {
                val sibCols = """[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]"""
                slots.add(
                    """{"id":"sib_tbl","component":"table@1","binding":"${extraBinding.first}",""" +
                        """"props":{"caption":"Sibling","columns":$sibCols}}""",
                )
            }
            return slots
        }

        private fun extraBindingJson(
            extraBinding: Pair<String, String>?,
            pipelineVersion: Int,
            extraBindingOptional: Boolean,
            extraBindingPageable: Boolean,
            pageSize: Int,
        ): String =
            extraBinding
                ?.let { (bId, pName) ->
                    val extPaging = pagingJson(extraBindingPageable, pageSize)
                    ""","$bId":{"pipeline":"$pName@$pipelineVersion","shape":"StaffSummary@1/public",""" +
                        """"cardinality":"many","required":${!extraBindingOptional},"inputs":{},""" +
                        """"fields":{"name":"display_name","title":"job_title"}$extPaging}"""
                }.orEmpty()
    }
}
