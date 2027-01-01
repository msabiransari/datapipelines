package co.datapipelines.browser

import com.microsoft.playwright.APIRequestContext
import com.microsoft.playwright.options.RequestOptions
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class SeededBrowserPage(
    val pageId: UUID,
    val bodyHash: String,
    val previewScope: String,
)

internal class BrowserPreviewAuthInitializer : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(applicationContext: ConfigurableApplicationContext) {
        val portClass = Class.forName("co.datapipelines.pages.LivePreviewAuthorizationPort")
        val admittedClass = Class.forName("co.datapipelines.pages.LivePreviewAuthResult\$Admitted")
        val channelClass = Class.forName("co.datapipelines.pages.PagesChannel")
        val uiChannel = channelClass.enumConstants.first { it.toString() == "UI" }
        val admittedCtor =
            admittedClass.getDeclaredConstructor(
                UUID::class.java,
                String::class.java,
                channelClass,
                Boolean::class.javaPrimitiveType,
                Set::class.java,
            )
        val proxy =
            Proxy.newProxyInstance(portClass.classLoader, arrayOf(portClass)) { _, method, args ->
                when (method.name) {
                    "authorize" -> {
                        val sessionId = (args?.getOrNull(3) as? String) ?: "sess-browser-1353"
                        val actorId = (args?.getOrNull(4) as? UUID) ?: PagesDeliveryBrowserFixture.ADMIN_ID
                        admittedCtor.newInstance(actorId, sessionId, uiChannel, true, null)
                    }

                    "toString" -> {
                        "BrowserTestLivePreviewAuthorizationPort"
                    }

                    "hashCode" -> {
                        0
                    }

                    "equals" -> {
                        false
                    }

                    else -> {
                        null
                    }
                }
            }
        applicationContext.beanFactory.registerSingleton("browserTestLivePreviewAuthorizationPort", proxy)
        val adapterClass = Class.forName("co.datapipelines.application.pages.ContentStoreCredentialAdapter")
        val encryptorClass = Class.forName("co.datapipelines.datasources.crypto.CredentialEncryptor")
        val adapterCtor = adapterClass.getDeclaredConstructor(encryptorClass, Path::class.java)
        applicationContext.beanFactory.addBeanPostProcessor(
            object : org.springframework.beans.factory.config.BeanPostProcessor {
                override fun postProcessAfterInitialization(
                    bean: Any,
                    beanName: String,
                ): Any {
                    if (beanName == "contentStoreCredentials") {
                        val enc = applicationContext.getBean(encryptorClass)
                        return adapterCtor.newInstance(enc, PagesDeliveryBrowserTest.secretsDir())
                    }
                    return bean
                }
            },
        )
    }
}

@Suppress("TooManyFunctions", "LargeClass")
internal class PagesDeliveryBrowserFixture : AutoCloseable {
    val fixtureDir: Path =
        Files.createDirectories(
            Path.of(System.getProperty("java.io.tmpdir")).resolve(
                "p" +
                    UUID
                        .randomUUID()
                        .toString()
                        .replace("-", "")
                        .take(6),
            ),
        )
    val ingressDir: Path = Files.createDirectories(fixtureDir.resolve("i"))
    val witnessDir: Path = Files.createDirectories(fixtureDir.resolve("w"))
    val custodyDir: Path = Files.createDirectories(fixtureDir.resolve("c"))
    val secretsDir: Path = Files.createDirectories(fixtureDir.resolve("s")).toRealPath()
    val enrollmentFile: Path = custodyDir.resolve("enrollment.json")
    val fleetFile: Path = fixtureDir.resolve("fleet.json")
    val fleetSha: String
    val ingressFile: Path = ingressDir.resolve("pages-ingress.json")
    val caddyHostsFile: Path = ingressDir.resolve("caddy-hosts.conf")
    val recoveryFile: Path = fixtureDir.resolve("preview-recovery.json")
    val handoffPwFile: Path = fixtureDir.resolve("handoff.pw")
    val recoveryPwFile: Path = fixtureDir.resolve("recovery.pw")
    val aclFile: Path = fixtureDir.resolve("pages-users.acl")

    val network: Network = Network.newNetwork()
    private var witnessWriter: AutoCloseable? = null
    val postgres: PostgreSQLContainer =
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("datapipelines")
            .withUsername("datapipelines")
            .withPassword("datapipelines")
    val redis: GenericContainer<*>
    val caddy: GenericContainer<*>

    val httpsPort: Int
    val edgeIp: String
    val gatewayIp: String
    val platformOrigin: String
    val previewOrigin: String
    val customerOrigin: String

    init {
        PagesDeliveryBrowserWitnessSupport.setPosixMode(fixtureDir, "rwxr-xr-x")
        PagesDeliveryBrowserWitnessSupport.setPosixMode(ingressDir, "rwxr-xr-x")
        Files.writeString(handoffPwFile, HANDOFF_PASSWORD)
        Files.writeString(recoveryPwFile, RECOVERY_PASSWORD)
        Files.writeString(aclFile, PagesDeliveryBrowserWitnessSupport.buildRedisAcl(HANDOFF_PASSWORD, RECOVERY_PASSWORD))
        PagesDeliveryBrowserWitnessSupport.setPosixMode(aclFile, "rw-r--r--")
        Files.writeString(caddyHostsFile, "# pending prepare-mixed\n")
        PagesDeliveryBrowserWitnessSupport.setPosixMode(caddyHostsFile, "rw-r--r--")

        fleetSha = PagesDeliveryBrowserWitnessSupport.writeFleetCapabilities(fleetFile)
        postgres.start()
        val contentSpec = provisionBrowserContentStore()
        witnessWriter =
            PagesDeliveryBrowserWitnessSupport.provisionEnrolledWitness(
                INSTALLATION_ID,
                witnessDir,
                enrollmentFile,
                contentSpec,
            )

        redis =
            GenericContainer(DockerImageName.parse("redis:7-alpine"))
                .withExposedPorts(6379)
                .withFileSystemBind(aclFile.toAbsolutePath().toString(), "/etc/redis/pages-users.acl", BindMode.READ_ONLY)
                .withCommand("redis-server", "--aclfile", "/etc/redis/pages-users.acl")
        redis.start()

        val caddyDir = Path.of(requireNotNull(System.getProperty("dp.pages.caddyDir")) { "Missing dp.pages.caddyDir" })
        caddy =
            GenericContainer(ImageFromDockerfile("dp1353-browser-caddy", true).withFileFromPath(".", caddyDir))
                .withNetwork(network)
                .withExposedPorts(8443)
                .withFileSystemBind(ingressDir.toAbsolutePath().toString(), "/run/pages-ingress", BindMode.READ_ONLY)
                .waitingFor(Wait.forLogMessage(".*serving initial configuration.*", 1).withStartupTimeout(Duration.ofSeconds(60)))
        caddy.start()

        httpsPort = caddy.getMappedPort(8443)
        val netCfg =
            caddy.containerInfo.networkSettings.networks.values
                .first()
        edgeIp = requireNotNull(netCfg.ipAddress?.takeIf { it.isNotBlank() }) { "Caddy container IP missing" }
        gatewayIp = requireNotNull(netCfg.gateway?.takeIf { it.isNotBlank() }) { "Docker bridge gateway IP missing" }

        platformOrigin = "https://platform.localhost:$httpsPort"
        previewOrigin = "https://preview.localhost:$httpsPort"
        customerOrigin = "https://site.localhost:$httpsPort"

        runRecoverPreview()
        runPrepareIngress(upstreamAddress = "$gatewayIp:8080")
    }

    fun reloadCaddyForAppPort(appPort: Int) {
        runPrepareIngress(upstreamAddress = "$gatewayIp:$appPort")
        val res = caddy.execInContainer("caddy", "reload", "--config", "/etc/caddy/Caddyfile", "--adapter", "caddyfile")
        check(res.exitCode == 0) { "Caddy reload failed (${res.exitCode}): ${res.stdout}\n${res.stderr}" }
    }

    fun seedPageableDirectoryFixture(
        context: ApplicationContext,
        api: APIRequestContext,
    ): SeededBrowserPage {
        seedWorkspaceUserAndStaffTable()
        val jwt = buildAdminJwt()
        val dsIncarnation = registerAndCertifyDatasource(api, jwt)
        createAndReleaseSqlTemplate(api, jwt)
        val pipeInfo = createAndReleasePipeline(api, jwt)
        val shapeId = seedReleasedShape(context)
        val (pageId, bodyHash) = seedReleasedPageablePage(context, pipeInfo.first)
        seedSiteAndExposureGrant(context, dsIncarnation, shapeId, pageId)
        attachEditorialFaqFixture(context, api, jwt)
        return SeededBrowserPage(pageId, bodyHash, "/preview/$pageId/$bodyHash")
    }

    private fun provisionBrowserContentStore(): BrowserContentBindingSpec {
        val schema = CONTENT_SCHEMA
        val systemId =
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                conn.createStatement().use { st ->
                    st.execute("""CREATE ROLE "$CONTENT_MIG_ROLE" LOGIN PASSWORD '$CONTENT_ROLE_PASS'""")
                    st.execute("""CREATE ROLE "$CONTENT_READER_ROLE" LOGIN PASSWORD '$CONTENT_ROLE_PASS'""")
                    st.execute("""CREATE ROLE "$CONTENT_WRITER_ROLE" LOGIN PASSWORD '$CONTENT_ROLE_PASS'""")
                    st.execute("""GRANT CREATE ON DATABASE "${postgres.databaseName}" TO "$CONTENT_MIG_ROLE"""")
                    st.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$CONTENT_MIG_ROLE"""")
                    st.executeQuery("SELECT system_identifier::text FROM pg_catalog.pg_control_system()").use { rs ->
                        check(rs.next())
                        rs.getString(1)
                    }
                }
            }
        val installSql = findInstallSqlPath()
        val rawSql = Files.readString(installSql)
        val checksum = sha256Hex(rawSql.toByteArray(Charsets.UTF_8))
        val ddl =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", CONTENT_READER_ROLE)
                .replace("\${writerRole}", CONTENT_WRITER_ROLE)
                .replace("\${workspaceId}", WORKSPACE_ID.toString())
                .replace("\${bindingId}", CONTENT_BINDING_ID.toString())
                .replace("\${schemaChecksum}", checksum)
        DriverManager.getConnection(postgres.jdbcUrl, CONTENT_MIG_ROLE, CONTENT_ROLE_PASS).use { conn ->
            conn.createStatement().use { it.execute(ddl) }
        }
        Files.writeString(
            secretsDir.resolve("r_faq"),
            """{"username":"$CONTENT_READER_ROLE","password":"$CONTENT_ROLE_PASS"}""",
        )
        Files.writeString(
            secretsDir.resolve("w_faq"),
            """{"username":"$CONTENT_WRITER_ROLE","password":"$CONTENT_ROLE_PASS"}""",
        )
        return BrowserContentBindingSpec(
            workspaceId = WORKSPACE_ID,
            bindingId = CONTENT_BINDING_ID,
            host = postgres.host,
            port = postgres.firstMappedPort,
            database = postgres.databaseName,
            schema = schema,
            systemIdentifier = systemId,
        )
    }

    private fun findInstallSqlPath(): Path {
        val raw =
            requireNotNull(System.getProperty("dp.pages.contentStoreInstallSql")) {
                "Missing dp.pages.contentStoreInstallSql"
            }
        val path = Path.of(raw)
        check(Files.exists(path)) { "content-store install.sql not found at $path" }
        return path
    }

    @Suppress("LongMethod")
    private fun attachEditorialFaqFixture(
        context: ApplicationContext,
        api: APIRequestContext,
        adminJwt: String,
    ) {
        seedViewerUserRow()
        val faqShapeId = seedReleasedFaqShape(context)
        val compat = context.getBean("designCompatibility")
        val stores = checkNotNull(compat.javaClass.getMethod("getContentStores").invoke(compat)) { "contentStores null" }
        val fleet = compat.javaClass.getMethod("getFleet").invoke(compat)
        val siteRev =
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                conn.prepareStatement("SELECT revision FROM sites WHERE workspace_id = ? AND id = ?").use { ps ->
                    ps.setObject(1, WORKSPACE_ID)
                    ps.setObject(2, SITE_ID)
                    ps.executeQuery().use { rs ->
                        check(rs.next())
                        rs.getLong(1)
                    }
                }
            }
        val attachReqClass = Class.forName("co.datapipelines.pages.ContentStoreAttachRequest")
        val attachReq =
            attachReqClass
                .getDeclaredConstructor(
                    UUID::class.java,
                    UUID::class.java,
                    Long::class.javaPrimitiveType,
                    UUID::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                ).newInstance(
                    WORKSPACE_ID,
                    SITE_ID,
                    siteRev,
                    CONTENT_BINDING_ID,
                    postgres.host,
                    postgres.firstMappedPort,
                    postgres.databaseName,
                    CONTENT_SCHEMA,
                    "r_faq",
                    "w_faq",
                )
        val fleetClass = Class.forName("co.datapipelines.pages.PagesCapabilities")
        val noopAuth: () -> Unit = {}
        val nextRev =
            stores.javaClass
                .getMethod("attach", attachReqClass, fleetClass, Function0::class.java)
                .invoke(stores, attachReq, fleet, noopAuth) as Long
        val mapResp =
            api.put(
                "$platformOrigin/api/system/v1/workspaces/$WORKSPACE_ID/sites/$SITE_ID/editor-shapes/faq",
                RequestOptions
                    .create()
                    .setHeader("Content-Type", "application/json")
                    .setHeader("Cookie", "dp_session=$adminJwt; dp_csrf=$CSRF_TOKEN")
                    .setHeader("DP-CSRF-Token", CSRF_TOKEN)
                    .setHeader("X-DP-Workspace", WORKSPACE_NAME)
                    .setData("""{"expected_revision":$nextRev,"value":{"shape":"FaqEntry@1"}}"""),
            )
        check(mapResp.status() == 200) {
            "Set editor shape mapping failed (${mapResp.status()}, faqShapeId=$faqShapeId): ${mapResp.text()}"
        }
    }

    private fun seedViewerUserRow() {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            insertHumanUserIfAbsent(conn, VIEWER_ID, VIEWER_EMAIL, "Browser Viewer", isAdmin = false)
            conn
                .prepareStatement(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'viewer') ON CONFLICT DO NOTHING",
                ).use { ps ->
                    ps.setObject(1, WORKSPACE_ID)
                    ps.setObject(2, VIEWER_ID)
                    ps.executeUpdate()
                }
            conn
                .prepareStatement(
                    """
                    INSERT INTO public.member_authenticators (
                        member_id, status, secret_sealed, encryption_key_version, epoch, last_accepted_step, enrolled_at
                    ) VALUES (?, 'ACTIVE', ?, 1, 1, 0, NOW()) ON CONFLICT (member_id) DO NOTHING
                    """.trimIndent(),
                ).use { ps ->
                    ps.setObject(1, VIEWER_ID)
                    ps.setBytes(2, ByteArray(32).also { it[0] = 2 })
                    ps.executeUpdate()
                }
        }
    }

    private fun seedReleasedFaqShape(context: ApplicationContext): UUID {
        val shapeId = UUID.randomUUID()
        val bodyJson =
            """
            {"name":"FaqEntry","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"featured","label":"Featured","type":"BOOLEAN","nullable":false}],
             "projections":{"public":["question","featured"],"editor":["question","featured"]}}
            """.trimIndent()
        val (canonical, digest, pinsJson) = compileDesignReflective(context, "SHAPE", shapeId, bodyJson)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO shapes (id, workspace_id, name, current_version, revision, next_version) " +
                        "VALUES (?, ?, 'FaqEntry', NULL, 1, 2)",
                ).use {
                    it.setObject(1, shapeId)
                    it.setObject(2, WORKSPACE_ID)
                    it.executeUpdate()
                }
            conn
                .prepareStatement(
                    """
                    INSERT INTO shape_versions (
                        workspace_id, object_id, version, status, schema_format,
                        body_json, body_hash, pins_json, requirements_json,
                        created_by, created_at, released_at, released_by
                    ) VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?, now(), now(), ?)
                    """.trimIndent(),
                ).use {
                    it.setObject(1, WORKSPACE_ID)
                    it.setObject(2, shapeId)
                    it.setString(3, canonical)
                    it.setString(4, digest)
                    it.setString(5, pinsJson)
                    it.setObject(6, ADMIN_ID)
                    it.setObject(7, ADMIN_ID)
                    it.executeUpdate()
                }
            conn.prepareStatement("UPDATE shapes SET current_version = 1 WHERE id = ?").use {
                it.setObject(1, shapeId)
                it.executeUpdate()
            }
        }
        return shapeId
    }

    /** Records a live sign-in of [member] and returns its id, as a completed sign-in leaves it (#1239). */
    private fun openSignIn(member: UUID): UUID {
        val id = UUID.randomUUID()
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO public.oauth_system_ceremonies " +
                        "(id, member_id, origin, login_method, factor_epoch, created_at, expires_at) " +
                        "VALUES (?, ?, 'https://browser.example', 'pwd', 1, NOW(), NOW() + INTERVAL '8 hours')",
                ).use { ps ->
                    ps.setObject(1, id)
                    ps.setObject(2, member)
                    ps.executeUpdate()
                }
        }
        return id
    }

    internal fun buildViewerJwt(): String {
        val now = Instant.now().epochSecond
        val signIn = openSignIn(VIEWER_ID)
        val header = b64Url("""{"alg":"HS256","typ":"JWT"}""")
        val payload =
            b64Url(
                """{"sub":"$VIEWER_ID","email":"$VIEWER_EMAIL","name":"Browser Viewer","iss":"datapipelines",""" +
                    """"iat":$now,"exp":${now + 3600},"active_workspace":"$WORKSPACE_NAME",""" +
                    """"mfa_at":$now,"mfa_epoch":1,"primary_at":$now,"sign_in":"$signIn"}""",
            )
        val sig =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(Base64.getDecoder().decode(JWT_SECRET), "HmacSHA256"))
                b64Url(doFinal("$header.$payload".toByteArray(Charsets.UTF_8)))
            }
        return "$header.$payload.$sig"
    }

    fun mintPreviewHandoff(
        context: ApplicationContext,
        pageId: UUID,
        bodyHash: String,
    ): String {
        val cmd = context.getBean("livePreviewCommand")
        val reqClass = Class.forName("co.datapipelines.application.pages.LivePreviewMintRequest")
        val channelClass = Class.forName("co.datapipelines.pages.PagesChannel")
        val uiChannel = channelClass.enumConstants.first { it.toString() == "UI" }
        val ctor =
            reqClass.getDeclaredConstructor(
                UUID::class.java,
                UUID::class.java,
                UUID::class.java,
                Int::class.javaObjectType,
                String::class.java,
                Map::class.java,
                String::class.java,
                String::class.java,
                UUID::class.java,
                channelClass,
                Long::class.javaPrimitiveType,
            )
        val request =
            ctor.newInstance(
                WORKSPACE_ID,
                SITE_ID,
                pageId,
                1,
                bodyHash,
                emptyMap<String, List<String>>(),
                null,
                "sess-browser-1353",
                ADMIN_ID,
                uiChannel,
                60L,
            )
        val outcome = cmd.javaClass.getMethod("mint", reqClass).invoke(cmd, request)
        val outcomeName = outcome.javaClass.simpleName
        check(outcomeName == "Minted") { "LivePreviewCommand.mint refused: $outcome" }
        return outcome.javaClass.getMethod("getToken").invoke(outcome) as String
    }

    private lateinit var customerJdbcUrl: String

    private fun seedWorkspaceUserAndStaffTable() {
        val baseUrl = postgres.jdbcUrl.substringBefore('?').substringBeforeLast('/')
        val adminUrl = "$baseUrl/postgres"
        val custDb = "browser_cust_db"
        customerJdbcUrl = "$baseUrl/$custDb"
        DriverManager.getConnection(adminUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("""CREATE ROLE "$STAFF_RO_ROLE" LOGIN PASSWORD '$STAFF_RO_PASS' NOSUPERUSER""")
                st.execute("""CREATE DATABASE "$custDb" OWNER "${postgres.username}"""")
            }
        }
        DriverManager.getConnection(customerJdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE public.browser_staff (
                        staff_id INT PRIMARY KEY,
                        display_name TEXT NOT NULL,
                        job_title TEXT NOT NULL
                    );
                    INSERT INTO public.browser_staff (staff_id, display_name, job_title) VALUES
                      (1, 'Alice', 'marker-1353-row-1'),
                      (2, 'Bob', 'marker-1353-row-2');
                    GRANT CONNECT ON DATABASE "$custDb" TO "$STAFF_RO_ROLE";
                    GRANT USAGE ON SCHEMA public TO "$STAFF_RO_ROLE";
                    GRANT SELECT ON TABLE public.browser_staff TO "$STAFF_RO_ROLE";
                    """.trimIndent(),
                )
            }
        }
        seedWorkspaceAndAdminRows()
    }

    private fun seedWorkspaceAndAdminRows() {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO workspaces (id, name, display_name, is_personal, is_deleted, deactivated_at) " +
                        "VALUES (?, ?, 'Browser Pages WS', false, false, NULL) ON CONFLICT DO NOTHING",
                ).use { ps ->
                    ps.setObject(1, WORKSPACE_ID)
                    ps.setString(2, WORKSPACE_NAME)
                    ps.executeUpdate()
                }
            insertHumanUserIfAbsent(conn, ADMIN_ID, ADMIN_EMAIL, "Browser Admin", isAdmin = true)
            conn
                .prepareStatement(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'workspace_admin') ON CONFLICT DO NOTHING",
                ).use { ps ->
                    ps.setObject(1, WORKSPACE_ID)
                    ps.setObject(2, ADMIN_ID)
                    ps.executeUpdate()
                }
            conn
                .prepareStatement(
                    """
                    INSERT INTO public.member_authenticators (
                        member_id, status, secret_sealed, encryption_key_version, epoch, last_accepted_step, enrolled_at
                    ) VALUES (?, 'ACTIVE', ?, 1, 1, 0, NOW()) ON CONFLICT (member_id) DO NOTHING
                    """.trimIndent(),
                ).use { ps ->
                    ps.setObject(1, ADMIN_ID)
                    ps.setBytes(2, ByteArray(32).also { it[0] = 1 })
                    ps.executeUpdate()
                }
        }
    }

    private fun registerAndCertifyDatasource(
        api: APIRequestContext,
        jwt: String,
    ): UUID {
        val body =
            """{"name":"$DS_NAME","display_name":"Browser Staff RO","dialect":"POSTGRES",""" +
                """"jdbc_url":"${escapeJson(customerJdbcUrl)}","is_readonly":true,""" +
                """"credential":{"kind":"password","username":"$STAFF_RO_ROLE","secret":"$STAFF_RO_PASS"}}"""
        val resp = postPlatformJson(api, jwt, "/api/v1/datasources", body)
        check(resp.status() == 201) { "Register datasource failed (${resp.status()}): ${resp.text()}" }
        return DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            val (incId, gen) =
                conn
                    .prepareStatement(
                        "SELECT incarnation_id, generation FROM public.datasources WHERE name = ? AND is_deleted = FALSE",
                    ).use {
                        it.setString(1, DS_NAME)
                        it.executeQuery().use { rs ->
                            check(rs.next())
                            rs.getObject(1, UUID::class.java) to rs.getLong(2)
                        }
                    }
            conn
                .prepareStatement(
                    "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) " +
                        "VALUES (?, ?, 'browser-1353-cert') ON CONFLICT DO NOTHING",
                ).use {
                    it.setObject(1, incId)
                    it.setLong(2, gen)
                    it.executeUpdate()
                }
            incId
        }
    }

    private fun createAndReleaseSqlTemplate(
        api: APIRequestContext,
        jwt: String,
    ) {
        val sql =
            "SELECT staff_id, display_name, job_title FROM public.browser_staff " +
                "ORDER BY staff_id ASC OFFSET :start_row LIMIT :fetch_rows"
        val createBody =
            """{"id":"$SQL_TEMPLATE_ID","display_name":"Browser Staff SQL",""" +
                """"description":"Browser pageable staff query","type":"sql","dialect":"POSTGRES","body":"${escapeJson(sql)}"}"""
        val created = postPlatformJson(api, jwt, "/api/v1/templates", createBody)
        check(created.status() == 201) { "Create SQL template failed (${created.status()}): ${created.text()}" }
        val hash = extractJsonString(created.text(), "body_hash")
        val rel = postPlatformJson(api, jwt, "/api/v1/templates/release", """{"name":"$SQL_TEMPLATE_ID"}""", ifMatch = hash)
        check(rel.status() == 200) { "Release SQL template failed (${rel.status()}): ${rel.text()}" }
    }

    private fun createAndReleasePipeline(
        api: APIRequestContext,
        jwt: String,
    ): Pair<String, UUID> {
        val pipeDoc =
            """{"schema_version":1,"name":"$PIPELINE_NAME","display_name":"Browser Staff Directory",""" +
                """"description":"Pageable staff pipeline",""" +
                """"parameters":{"start_row":{"type":"INTEGER","required":true},"fetch_rows":{"type":"INTEGER","required":true}},""" +
                """"nodes":[{"id":"query_staff","type":"DQL","source":"$DS_NAME",""" +
                """"template":{"id":"$SQL_TEMPLATE_ID","version":1},"output":{"target":"caller"}}]}"""
        val created = postPlatformJson(api, jwt, "/api/v1/pipelines", pipeDoc)
        check(created.status() == 201) { "Create pipeline failed (${created.status()}): ${created.text()}" }
        val text = created.text()
        val id =
            UUID.fromString(
                Regex(""""id"\s*:\s*"([0-9a-fA-F-]{36})"""")
                    .find(text)
                    ?.groupValues
                    ?.get(1)
                    ?: error("Missing pipeline UUID id in: $text"),
            )
        val hash = extractJsonString(text, "body_hash")
        val released = postPlatformJson(api, jwt, "/api/v1/pipelines/$id/release", "{}", ifMatch = hash)
        check(released.status() == 200) { "Release pipeline failed (${released.status()}): ${released.text()}" }
        return PIPELINE_NAME to id
    }

    private fun seedReleasedShape(context: ApplicationContext): UUID {
        val shapeId = UUID.randomUUID()
        val shapeJson =
            """
            {"name":"StaffSummary","fields":[
              {"id":"name","label":"Name","type":"STRING","nullable":false},
              {"id":"title","label":"Title","type":"STRING","nullable":false}],
             "projections":{"public":["name","title"],"editor":["name","title"]}}
            """.trimIndent()
        val (canonical, digest, pinsJson) = compileDesignReflective(context, "SHAPE", shapeId, shapeJson)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO shapes (id, workspace_id, name, current_version, revision, next_version) " +
                        "VALUES (?, ?, 'StaffSummary', NULL, 1, 2)",
                ).use {
                    it.setObject(1, shapeId)
                    it.setObject(2, WORKSPACE_ID)
                    it.executeUpdate()
                }
            conn
                .prepareStatement(
                    """
                    INSERT INTO shape_versions (
                        workspace_id, object_id, version, status, schema_format,
                        body_json, body_hash, pins_json, requirements_json,
                        created_by, created_at, released_at, released_by
                    ) VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?, now(), now(), ?)
                    """.trimIndent(),
                ).use {
                    it.setObject(1, WORKSPACE_ID)
                    it.setObject(2, shapeId)
                    it.setString(3, canonical)
                    it.setString(4, digest)
                    it.setString(5, pinsJson)
                    it.setObject(6, ADMIN_ID)
                    it.setObject(7, ADMIN_ID)
                    it.executeUpdate()
                }
            conn.prepareStatement("UPDATE shapes SET current_version = 1 WHERE id = ?").use {
                it.setObject(1, shapeId)
                it.executeUpdate()
            }
        }
        return shapeId
    }

    private fun seedReleasedPageablePage(
        context: ApplicationContext,
        pipelineName: String,
    ): Pair<UUID, String> {
        val pageId = UUID.randomUUID()
        val pageJson = pageableDirectoryDesignJson(pipelineName)
        val (canonical, digest, pinsJson) = compileDesignReflective(context, "PAGE", pageId, pageJson)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO pages (id, workspace_id, name, current_version, revision, next_version) " +
                        "VALUES (?, ?, 'Directory', NULL, 1, 2)",
                ).use {
                    it.setObject(1, pageId)
                    it.setObject(2, WORKSPACE_ID)
                    it.executeUpdate()
                }
            conn
                .prepareStatement(
                    """
                    INSERT INTO page_versions (
                        workspace_id, object_id, version, status, schema_format,
                        body_json, body_hash, pins_json, requirements_json,
                        created_by, created_at, released_at, released_by
                    ) VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?, now(), now(), ?)
                    """.trimIndent(),
                ).use {
                    it.setObject(1, WORKSPACE_ID)
                    it.setObject(2, pageId)
                    it.setString(3, canonical)
                    it.setString(4, digest)
                    it.setString(5, pinsJson)
                    it.setObject(6, ADMIN_ID)
                    it.setObject(7, ADMIN_ID)
                    it.executeUpdate()
                }
            conn.prepareStatement("UPDATE pages SET current_version = 1 WHERE id = ?").use {
                it.setObject(1, pageId)
                it.executeUpdate()
            }
        }
        return pageId to digest
    }

    private fun pageableDirectoryDesignJson(pipelineName: String): String =
        """
        {
          "name":"Directory",
          "site":"community",
          "route":"/directory",
          "title":"Staff Directory",
          "metadata":{"description":"Browser Staff Directory","index":true},
          "layout":"single-column@1",
          "theme":{"preset":"light"},
          "access_policy":"public-directory",
          "slots":{"main":[
            {"id":"staff","component":"table@1","binding":"people","props":{"caption":"Staff","columns":[
              {"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}]},
          "parameters":{},
          "bindings":{
            "people":{
              "pipeline":"$pipelineName@1",
              "shape":"StaffSummary@1/public",
              "cardinality":"many",
              "required":true,
              "inputs":{},
              "fields":{"name":"display_name","title":"job_title"},
              "paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}
            }
          }
        }
        """.trimIndent()

    private fun seedSiteAndExposureGrant(
        context: ApplicationContext,
        dsIncarnation: UUID,
        shapeId: UUID,
        pageId: UUID,
    ) {
        val siteCommands = context.getBean("siteCommands")
        siteCommands.javaClass
            .getMethod("createDisabled", UUID::class.java, String::class.java)
            .invoke(siteCommands, WORKSPACE_ID, "community")
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "UPDATE sites SET id = ?, enabled = true WHERE workspace_id = ? AND name = 'community'",
                ).use {
                    it.setObject(1, SITE_ID)
                    it.setObject(2, WORKSPACE_ID)
                    it.executeUpdate()
                }
            conn
                .prepareStatement(
                    "INSERT INTO site_origins (workspace_id, site_id, authority) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                ).use {
                    it.setObject(1, WORKSPACE_ID)
                    it.setObject(2, SITE_ID)
                    it.setString(3, "site.localhost:$httpsPort")
                    it.executeUpdate()
                }
            conn
                .prepareStatement(
                    "INSERT INTO site_routes (workspace_id, site_id, page_id, exposed_version, route, skeleton, active) " +
                        "VALUES (?, ?, ?, 1, '/directory', '/directory', true) ON CONFLICT DO NOTHING",
                ).use {
                    it.setObject(1, WORKSPACE_ID)
                    it.setObject(2, SITE_ID)
                    it.setObject(3, pageId)
                    it.executeUpdate()
                }
            val sourcesJson = """{"$DS_NAME":"$dsIncarnation"}"""
            conn
                .prepareStatement(
                    """
                    INSERT INTO site_exposure_grants (
                        workspace_id, site_id, grant_id, sources_json, binding_id,
                        shape_id, shape_version, fields_json, pipeline_pin_json,
                        predicate_json, audience, enabled, revision
                    ) VALUES (?, ?, ?, ?::jsonb, NULL, ?, 1, '["name","title"]'::jsonb, NULL, '{}'::jsonb, 'public', true, 1)
                    """.trimIndent(),
                ).use {
                    it.setObject(1, WORKSPACE_ID)
                    it.setObject(2, SITE_ID)
                    it.setObject(3, UUID.randomUUID())
                    it.setString(4, sourcesJson)
                    it.setObject(5, shapeId)
                    it.executeUpdate()
                }
        }
    }

    private fun compileDesignReflective(
        context: ApplicationContext,
        kindName: String,
        objectId: UUID,
        bodyJson: String,
    ): Triple<String, String, String> {
        val compilation = context.getBean("designCompilation")
        val kindClass = Class.forName("co.datapipelines.pages.DesignKind")
        val kind = kindClass.enumConstants.first { it.toString() == kindName }
        val addrClass = Class.forName("co.datapipelines.pages.DesignAddress")
        val addr = addrClass.getDeclaredConstructor(UUID::class.java, kindClass, UUID::class.java).newInstance(WORKSPACE_ID, kind, objectId)
        val opClass = Class.forName("co.datapipelines.pages.DesignOperation")
        val op = opClass.enumConstants.first { it.toString() == "VALIDATE" }
        val originClass = Class.forName("co.datapipelines.pages.BodyOrigin")
        val origin = originClass.enumConstants.first { it.toString() == "SUBMITTED" }
        val resolverClass = Class.forName("co.datapipelines.pages.DesignResolver")
        val compileMethod =
            compilation.javaClass.getMethod(
                "compile",
                java.sql.Connection::class.java,
                addrClass,
                opClass,
                originClass,
                ByteArray::class.java,
                resolverClass,
            )
        return DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            val result = compileMethod.invoke(compilation, conn, addr, op, origin, bodyJson.toByteArray(Charsets.UTF_8), null)
            check(result.javaClass.simpleName == "Compiled") { "Design compile failed for $kindName: $result" }
            val design = result.javaClass.getMethod("getDesign").invoke(result)
            val canonical = (design.javaClass.getMethod("getCanonical").invoke(design) as ByteArray).toString(Charsets.UTF_8)
            val digest = design.javaClass.getMethod("getDigest").invoke(design) as String

            @Suppress("UNCHECKED_CAST")
            val pins = result.javaClass.getMethod("getPins").invoke(result) as List<Any>
            val pinsJson =
                pins.joinToString(",", prefix = "[", postfix = "]") { pin ->
                    val family = pin.javaClass.getMethod("getFamily").invoke(pin)
                    val name = pin.javaClass.getMethod("getName").invoke(pin)
                    val version = pin.javaClass.getMethod("getVersion").invoke(pin)
                    val released = pin.javaClass.getMethod("getReleased").invoke(pin)
                    val pinDigest = pin.javaClass.getMethod("getDigest").invoke(pin)
                    """{"family":"$family","name":"$name","version":$version,"released":$released,"digest":"$pinDigest"}"""
                }
            Triple(canonical, digest, pinsJson)
        }
    }

    private fun postPlatformJson(
        api: APIRequestContext,
        jwt: String,
        path: String,
        jsonBody: String,
        ifMatch: String? = null,
    ): com.microsoft.playwright.APIResponse {
        val opts =
            RequestOptions
                .create()
                .setHeader("Content-Type", "application/json")
                .setHeader("Cookie", "dp_session=$jwt; dp_csrf=$CSRF_TOKEN")
                .setHeader("DP-CSRF-Token", CSRF_TOKEN)
                .setHeader("X-DP-Workspace", WORKSPACE_NAME)
                .setData(jsonBody)
        if (ifMatch != null) opts.setHeader("If-Match", ifMatch)
        return api.post("$platformOrigin$path", opts)
    }

    internal fun buildAdminJwt(): String {
        val now = Instant.now().epochSecond
        val signIn = openSignIn(ADMIN_ID)
        val header = b64Url("""{"alg":"HS256","typ":"JWT"}""")
        val payload =
            b64Url(
                """{"sub":"$ADMIN_ID","email":"$ADMIN_EMAIL","name":"Browser Admin","iss":"datapipelines",""" +
                    """"iat":$now,"exp":${now + 3600},"active_workspace":"$WORKSPACE_NAME",""" +
                    """"mfa_at":$now,"mfa_epoch":1,"primary_at":$now,"sign_in":"$signIn"}""",
            )
        val sig =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(Base64.getDecoder().decode(JWT_SECRET), "HmacSHA256"))
                b64Url(doFinal("$header.$payload".toByteArray(Charsets.UTF_8)))
            }
        return "$header.$payload.$sig"
    }

    private fun runRecoverPreview() {
        val stateDir = Files.createDirectories(fixtureDir.resolve("recovery-state"))
        PagesDeliveryBrowserWitnessSupport.runPrepareMixedCli(
            fixtureDir,
            listOf(
                "--recover-preview",
                "--installation-id",
                INSTALLATION_ID.toString(),
                "--redis-host",
                redis.host,
                "--redis-port",
                redis.getMappedPort(6379).toString(),
                "--recovery-password-file",
                recoveryPwFile.toString(),
                "--output-file",
                recoveryFile.toString(),
                "--state-dir",
                stateDir.toString(),
                "--wait-ms",
                "10",
            ),
        )
    }

    private fun runPrepareIngress(upstreamAddress: String) {
        PagesDeliveryBrowserWitnessSupport.runPrepareMixedCli(
            fixtureDir,
            listOf(
                "prepare",
                "--enrollment-file",
                enrollmentFile.toString(),
                "--generation",
                "1",
                "--platform-origin",
                platformOrigin,
                "--preview-origin",
                previewOrigin,
                "--customer",
                "$WORKSPACE_ID|$SITE_ID|$customerOrigin",
                "--listener",
                "probe|probe|127.0.0.1|8080|127.0.0.1/32",
                "--listener",
                "external|external|0.0.0.0|8080|$edgeIp/32",
                "--upstream",
                upstreamAddress,
                "--output-dir",
                ingressDir.toString(),
            ),
        )
        PagesDeliveryBrowserWitnessSupport.setPosixMode(ingressFile, "rw-r--r--")
        PagesDeliveryBrowserWitnessSupport.setPosixMode(caddyHostsFile, "rw-r--r--")
    }

    private fun insertHumanUserIfAbsent(
        conn: Connection,
        id: UUID,
        email: String,
        displayName: String,
        isAdmin: Boolean,
    ) {
        val normalized = email.trim().lowercase()
        val exists =
            conn.prepareStatement("SELECT id FROM public.users WHERE id = ? OR email = ? LIMIT 1").use { ps ->
                ps.setObject(1, id)
                ps.setString(2, normalized)
                ps.executeQuery().use { rs -> rs.next() }
            }
        if (exists) return
        val identityId = UUID.randomUUID()
        conn
            .prepareStatement(
                """
                INSERT INTO public.auth_identities (
                    id, normalized_email, side, local_account_id, state, ever_active, generation, revision
                ) VALUES (?, ?, 'system', ?, 'ACTIVE', TRUE, nextval('public.auth_directory_generation_seq'), 1)
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, identityId)
                ps.setString(2, normalized)
                ps.setObject(3, id)
                ps.executeUpdate()
            }
        conn
            .prepareStatement(
                """
                INSERT INTO public.users (
                    id, email, display_name, provider, provider_subject, is_active, is_admin, kind,
                    auth_identity_id, auth_identity_side
                ) VALUES (?, ?, ?, 'local', ?, true, ?, 'human', ?, 'system')
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, id)
                ps.setString(2, normalized)
                ps.setString(3, displayName)
                ps.setString(4, id.toString())
                ps.setBoolean(5, isAdmin)
                ps.setObject(6, identityId)
                ps.executeUpdate()
            }
    }

    override fun close() {
        runCatching { witnessWriter?.close() }
        runCatching { caddy.stop() }
        runCatching { redis.stop() }
        runCatching { postgres.stop() }
        runCatching { network.close() }
        runCatching { fixtureDir.toFile().deleteRecursively() }
    }

    companion object {
        val INSTALLATION_ID: UUID = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val WORKSPACE_ID: UUID = UUID.fromString("22222222-3333-4444-8555-666666666666")
        val SITE_ID: UUID = UUID.fromString("33333333-4444-4555-8666-777777777777")
        val ADMIN_ID: UUID = UUID.fromString("44444444-5555-4666-8777-888888888888")
        val VIEWER_ID: UUID = UUID.fromString("55555555-6666-4777-8888-999999999999")
        val CONTENT_BINDING_ID: UUID = UUID.fromString("66666666-7777-4888-8999-aaaaaaaaaaaa")
        const val WORKSPACE_NAME = "pages-browser-ws"
        const val ADMIN_EMAIL = "pages-browser-admin@example.invalid"
        const val VIEWER_EMAIL = "pages-browser-viewer@example.invalid"
        private const val CONTENT_SCHEMA = "cs_browser_faq"
        private const val CONTENT_MIG_ROLE = "dp_mig_browser_faq"
        private const val CONTENT_READER_ROLE = "dp_rdr_browser_faq"
        private const val CONTENT_WRITER_ROLE = "dp_wtr_browser_faq"
        private const val CONTENT_ROLE_PASS = "browser_cs_pass_1354"
        const val JWT_SECRET = "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE="
        const val DB_ENCRYPTION_KEY = "dGVzdC1kYi1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyE="
        internal const val CSRF_TOKEN = "browser-1353-csrf"
        private const val HANDOFF_PASSWORD = "handoff-browser-secret-1353"
        private const val RECOVERY_PASSWORD = "recovery-browser-secret-1353"
        private const val STAFF_RO_ROLE = "dp_browser_staff_ro"
        private const val STAFF_RO_PASS = "browser_ro_pass_1353"
        private const val DS_NAME = "browser_staff_pg"
        private const val SQL_TEMPLATE_ID = "p7/browser_staff_sql"
        private const val PIPELINE_NAME = "people/browser-directory"

        fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun escapeJson(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun extractJsonString(
            json: String,
            key: String,
        ): String =
            Regex(""""$key"\s*:\s*"([^"]+)"""")
                .find(json)
                ?.groupValues
                ?.get(1)
                ?: error("Missing JSON string key '$key' in: $json")

        private fun b64Url(text: String): String = b64Url(text.toByteArray(Charsets.UTF_8))

        private fun b64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
