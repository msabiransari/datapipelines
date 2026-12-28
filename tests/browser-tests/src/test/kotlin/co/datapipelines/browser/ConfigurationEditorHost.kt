package co.datapipelines.browser

import co.datapipelines.integration.ConfigurationCachingProxy
import com.google.gson.JsonParser
import com.microsoft.playwright.Browser
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import de.mkammerer.argon2.Argon2Factory
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.SecureRandom
import java.sql.DriverManager
import java.sql.Statement
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One disposable installation with a separate browser session for each actor. */
internal class ConfigurationEditorHost : AutoCloseable {
    private val postgres = PostgreSQLContainer("postgres:16-alpine")
    private val redis = GenericContainer("redis:7-alpine").withExposedPorts(6379)
    private val contexts = mutableListOf<ConfigurableApplicationContext>()
    private val processes = mutableListOf<Process>()
    private val brokers = mutableListOf<GenericContainer<*>>()
    private val proxies = mutableListOf<ConfigurationCachingProxy>()
    private val key = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
    private val playwright = Playwright.create()
    private val browser: Browser = playwright.chromium().launch()
    private val directory =
        java.nio.file.Files
            .createTempDirectory("editor-")
            .toFile()

    fun start(): ConfigurationEditorHost {
        postgres.start()
        MetadataLogins.provision(postgres.jdbcUrl, postgres.username, postgres.password)
        redis.start()
        return this
    }

    fun server(
        fixture: Boolean = false,
        deployedDays: Int? = null,
        revised: Boolean = false,
        business: Boolean = false,
    ): String {
        val port = ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
        val proxy = ConfigurationCachingProxy(URI("http://127.0.0.1:$port"))
        proxies += proxy
        val flags = flags(port, proxy.uri) + "--datapipelines.business.enabled=$business"
        if (fixture) startFixture(flags, revised) else startJar(flags, proxy.uri, deployedAs(deployedDays), shippedJar())
        return proxy.uri.toString()
    }

    /**
     * Starts [release] behind a listener of its own, with [environment] as its deployment input. Without [hints] it uses
     * another broker, so it hears nothing of the others and has no reconnect to notice.
     */
    fun packaged(
        release: Path = shippedJar(),
        environment: Map<String, String> = emptyMap(),
        hints: Boolean = true,
    ): ConfigurationCachingProxy {
        val port = ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
        val proxy = ConfigurationCachingProxy(URI("http://127.0.0.1:$port"))
        proxies += proxy
        startJar(flags(port, proxy.uri, if (hints) redis else apart), proxy.uri, environment, release)
        return proxy
    }

    private val apart: GenericContainer<*> by lazy {
        GenericContainer("redis:7-alpine").withExposedPorts(6379).also {
            brokers += it
            it.start()
        }
    }

    private fun shippedJar(): Path = Path.of(requireNotNull(System.getProperty("dp.bootJar.path")))

    private fun deployedAs(days: Int?): Map<String, String> = days?.let { mapOf(ACTIVITY_ALIAS to "$it") }.orEmpty()

    private fun flags(
        port: Int,
        origin: URI,
        broker: GenericContainer<*> = redis,
    ): List<String> =
        listOf(
            "--server.address=127.0.0.1",
            "--server.port=$port",
            "--logging.level.root=WARN",
            "--management.server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.flyway.user=${MetadataLogins.MIGRATOR}",
            "--spring.datasource.username=${MetadataLogins.RUNTIME}",
            "--datapipelines.redis.host=${broker.host}",
            "--datapipelines.redis.port=${broker.getMappedPort(6379)}",
            "--datapipelines.redis.password=",
            "--datapipelines.auth.local.enabled=true",
            "--datapipelines.auth.rate-limit.login-per-minute=100",
            "--datapipelines.auth.base-url=$origin",
            "--datapipelines.scheduler.enabled=false",
            "--datapipelines.posture=development",
        )

    private fun startFixture(
        flags: List<String>,
        revised: Boolean,
    ) {
        val args =
            flags +
                listOf(
                    "--spring.datasource.password=${postgres.password}",
                    "--spring.flyway.password=${postgres.password}",
                    "--datapipelines.jwt.secret=$key",
                    "--datapipelines.db.encryption-key=$key",
                    // Everything the application would say about a request is in the captured output.
                    "--logging.level.co.datapipelines=DEBUG",
                )
        contexts +=
            SpringApplicationBuilder(Class.forName("co.datapipelines.DatapipelinesApplication"))
                .initializers(ConfigurationEditorFixture.initializer(revised))
                .registerShutdownHook(false)
                .run(*args.toTypedArray())
    }

    private fun startJar(
        flags: List<String>,
        origin: URI,
        environment: Map<String, String>,
        release: Path,
    ) {
        val output = directory.resolve("server-${processes.size}.log")
        val temp = directory.resolve("tmp-${processes.size}").also { it.mkdirs() }
        val java = System.getProperty("java.home") + "/bin/java"
        // The temp flag stands in the in-place list so the child JVM guard (DEVELOPMENT.md §9.7) can read it first.
        val launch = ConfigurationReleaseLaunch.server(release, directory.toPath(), flags, environment, listOf("-Xmx1g"))
        val command = listOf(java, "-Djava.io.tmpdir=$temp") + launch
        val builder = ProcessBuilder(command).directory(directory).redirectErrorStream(true).redirectOutput(output)
        builder.environment().putAll(
            mapOf(
                "SPRING_FLYWAY_PASSWORD" to postgres.password,
                "SPRING_DATASOURCE_PASSWORD" to postgres.password,
                "DATAPIPELINES_JWT_SECRET" to key,
                "DATAPIPELINES_DB_ENCRYPTION_KEY" to key,
            ),
        )
        builder.environment().remove(ACTIVITY_ALIAS)
        ConfigurationReleaseLaunch.clean(builder.environment())
        builder.environment().putAll(environment)
        val child = builder.start()
        processes += child
        val build = release.fileName.toString().removeSuffix(".jar")
        println("event=rollout.launch release=$build pid=${child.pid()} sha256=${ConfigurationReleaseLaunch.digest(release)}")
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        while (child.isAlive && System.nanoTime() < deadline) {
            if (runCatching { origin.resolve("/ready").toURL().readText() }.isSuccess) return
            Thread.sleep(250)
        }
        val diagnostics = output.readLines().filter { "ERROR" in it || "Caused by" in it }.takeLast(5)
        error("Editor server failed to start: " + diagnostics.joinToString("\n").replace(key, "<redacted>"))
    }

    fun guest(): Page =
        browser.newContext().newPage().also {
            it.setDefaultTimeout(30_000.0)
            it.setDefaultNavigationTimeout(60_000.0)
        }

    fun signedIn(
        base: String,
        superAdmin: Boolean = true,
        member: Boolean = true,
        role: String = "workspace_admin",
    ): Page = person(base, superAdmin, member, role).page

    /** Signs a new person in. Without [member] they hold no membership at all, which the database confirms after the sign-in. */
    fun person(
        base: String,
        superAdmin: Boolean = true,
        member: Boolean = true,
        role: String = "workspace_admin",
    ): ConfigurationEditorPerson {
        val email = "editor-${UUID.randomUUID()}@browser.test"
        val password = "Editor-${UUID.randomUUID()}!"
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val random = SecureRandom()
        val token = (1..32).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        val id = UUID.fromString(seedStandaloneAdmin(postgres, email, password, key, token))
        require(role in setOf("viewer", "author", "promoter", "workspace_admin"))
        jdbc { connection ->
            connection.createStatement().use {
                it.execute("UPDATE workspace_members SET role = '$role' WHERE user_id = '$id'")
                if (!superAdmin) it.execute("UPDATE users SET is_admin = FALSE WHERE id = '$id'")
                if (!member) {
                    it.execute("DELETE FROM workspace_members WHERE user_id = '$id'")
                    // A sign-in without a membership joins the demo workspace while that one is active.
                    it.execute("UPDATE workspaces SET deactivated_at = now() WHERE name = 'demo' AND deactivated_at IS NULL")
                }
            }
        }
        val page = guest().also { loginAt(it, base, email, password, token) }
        check(memberships(id) == if (member) 1 else 0) { "The person holds ${memberships(id)} memberships after the sign-in" }
        return ConfigurationEditorPerson(id, page)
    }

    fun memberships(person: UUID): Int = count("SELECT count(*) FROM workspace_members WHERE user_id = '$person'")

    /** Only a boot with Business on creates this schema, so it tells the two settings of a host apart. */
    fun holdsBusinessSchema(): Boolean =
        count("SELECT count(*) FROM information_schema.tables WHERE table_schema = 'business_auth' AND table_name = 'installation'") == 1

    /** Leaves the instance without an active workspace, for good: whoever asks for this is the host's last check. */
    fun emptyInstance() = update("UPDATE workspaces SET deactivated_at = now() WHERE deactivated_at IS NULL")

    fun activeWorkspaces(): Int = count("SELECT count(*) FROM workspaces WHERE is_deleted = FALSE AND deactivated_at IS NULL")

    fun systemIdentity(): UUID {
        var id: UUID? = null
        jdbc { db ->
            db.createStatement().executeQuery("SELECT id FROM users WHERE kind = 'system'").use {
                check(it.next())
                id = it.getObject(1, UUID::class.java)
            }
        }
        return requireNotNull(id)
    }

    /** The session [token] with other [claims], signed again with this host's own secret. */
    fun signedAgain(
        token: String,
        claims: Map<String, Any>,
    ): String {
        val (header, payload) = token.split('.')
        val body = JsonParser.parseString(String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8)).asJsonObject
        for ((name, value) in claims) if (value is Number) body.addProperty(name, value) else body.addProperty(name, value.toString())
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val content = header + "." + encoder.encodeToString(body.toString().toByteArray(StandardCharsets.UTF_8))
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(Base64.getDecoder().decode(key), "HmacSHA256")) }
        return content + "." + encoder.encodeToString(mac.doFinal(content.toByteArray(StandardCharsets.UTF_8)))
    }

    fun editor(base: String): ConfigurationEditorPage = ConfigurationEditorPage(signedIn(base), base).open()

    /** Drafts of 2, 10 and 20 days in all five families. Fourteen days hold two of them and seven days hold one. */
    fun seedOverview() {
        jdbc { connection ->
            connection.createStatement().use { statement ->
                for (draft in DRAFTS) for (age in listOf(2, 10, 20)) check(statement.executeUpdate(draft.insert(age)) == 1)
            }
        }
    }

    /** The drafts of the last [days] days that [person] may see, by family, counted without the application. */
    fun recentDrafts(
        person: UUID,
        days: Int,
    ): Map<String, Int> = DRAFTS.associate { draft -> draft.objects.replace('_', '-') to count(draft.recent(person, days)) }

    /** The accepted targets of [key], newest revision first. */
    fun savedTargets(key: String): List<String> {
        val targets = mutableListOf<String>()
        jdbc { db ->
            db.prepareStatement("SELECT values_json -> ? FROM public.system_config_revisions ORDER BY revision DESC").use { query ->
                query.setString(1, key)
                query.executeQuery().use { while (it.next()) targets += it.getString(1).orEmpty() }
            }
        }
        return targets
    }

    /** One family's draft: its tables, the column that names its owner, and the columns of its body. */
    private class Draft(
        val objects: String,
        val versions: String,
        val reference: String,
        val body: String,
        val columns: String = "body_json",
        val owner: String = "created_by",
    ) {
        fun recent(
            person: UUID,
            days: Int,
        ): String =
            "SELECT count(DISTINCT o.id) FROM public.$objects o JOIN public.$versions v ON v.$reference = o.id " +
                "JOIN public.workspace_members m ON m.workspace_id = o.workspace_id AND m.user_id = '$person' " +
                "WHERE v.status = 'DRAFT' AND v.updated_at >= now() - make_interval(days => $days)"

        fun insert(age: Int): String =
            """
            WITH editor AS (
                SELECT m.user_id, m.workspace_id FROM public.workspace_members m
                JOIN public.users u ON u.id = m.user_id WHERE u.is_admin LIMIT 1
            ), item AS (
                INSERT INTO public.$objects (id, workspace_id, name, display_name, $owner)
                SELECT gen_random_uuid(), workspace_id, 'editor/draft_$age', 'Editor $age', user_id FROM editor
                RETURNING id, $owner AS person
            )
            INSERT INTO public.$versions (
                $reference, version, $columns, body_hash, status, created_by, created_at, updated_at
            )
            SELECT id, 1, $body, 'editor-' || id, 'DRAFT', person,
                now() - make_interval(days => ${age + 1}), now() - make_interval(days => $age)
            FROM item
            """.trimIndent()
    }

    /** Ends every current second factor, as an administrator's reset does. */
    fun resetFactors() = update("UPDATE public.member_authenticators SET epoch = epoch + 1")

    fun demote() = update("UPDATE users SET is_admin = false WHERE is_admin")

    fun promote(person: UUID) = update("UPDATE users SET is_admin = true WHERE id = '$person'")

    fun changes(): List<Int> =
        listOf("system_config_revisions", "system_config_commands", "system_config_settings")
            .map { count("SELECT count(*) FROM public.$it") }

    fun successfulSaveAudits(): Int = count("SELECT count(*) FROM public.system_config_audit WHERE action = 'save' AND outcome = 'success'")

    private fun count(query: String): Int {
        var number = 0
        jdbc { db ->
            db.createStatement().executeQuery(query).use {
                check(it.next())
                number = it.getInt(1)
            }
        }
        return number
    }

    private fun update(statement: String) = jdbc { db -> db.createStatement().use { it.execute(statement) } }

    private fun jdbc(work: (java.sql.Connection) -> Unit) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use(work)
    }

    override fun close() {
        try {
            browser.close()
            playwright.close()
        } finally {
            contexts.forEach { it.close() }
            processes.forEach { it.destroy() }
            processes.forEach { if (!it.waitFor(15, TimeUnit.SECONDS)) it.destroyForcibly().waitFor() }
            check(processes.none { it.isAlive }) { "An editor server outlived its case" }
            proxies.forEach { it.close() }
            brokers.forEach { it.stop() }
            redis.stop()
            postgres.stop()
            directory.deleteRecursively()
        }
    }

    private fun seedStandaloneAdmin(
        pg: PostgreSQLContainer,
        email: String,
        password: String,
        encryptionKey: String,
        totpSecret: String,
    ): String {
        val argon2 = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id)
        val hash = argon2.hash(2, 16384, 1, password.toCharArray())
        val userUuid = UUID.randomUUID()
        val userId = userUuid.toString()
        val keyBytes = Base64.getDecoder().decode(encryptionKey)
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(userId.toByteArray(StandardCharsets.UTF_8))
        val encrypted = cipher.doFinal(totpSecret.toByteArray(StandardCharsets.UTF_8))
        val sealed =
            ByteArray(1 + nonce.size + encrypted.size).apply {
                this[0] = 1.toByte()
                System.arraycopy(nonce, 0, this, 1, nonce.size)
                System.arraycopy(encrypted, 0, this, 1 + nonce.size, encrypted.size)
            }
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                val identityId = reserveLogin(st, userId, email)
                st.execute(
                    """
                    INSERT INTO users (
                        id, email, display_name, provider, provider_subject,
                        password_hash, must_change_password, is_active, is_admin,
                        kind, auth_identity_id, auth_identity_side
                    )
                    VALUES ('$userId', '$email', 'Pair Admin', 'local', '$email', '$hash', FALSE, TRUE, TRUE,
                        'human', '$identityId', 'system')
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO workspace_members (workspace_id, user_id, role)
                    SELECT id, '$userId', 'workspace_admin' FROM workspaces WHERE name = 'default'
                    """.trimIndent(),
                )
            }
            conn
                .prepareStatement(
                    """
                    INSERT INTO public.member_authenticators (
                        member_id, status, secret_sealed, encryption_key_version, epoch, last_accepted_step, enrolled_at
                    ) VALUES (?, 'ACTIVE', ?, 1, 1, 0, NOW())
                    """.trimIndent(),
                ).use { ps ->
                    ps.setObject(1, userUuid)
                    ps.setBytes(2, sealed)
                    ps.executeUpdate()
                }
        }
        return userId
    }

    /** The login-directory row that the schema requires of every person. */
    private fun reserveLogin(
        statement: Statement,
        userId: String,
        email: String,
    ): UUID {
        val identityId = UUID.randomUUID()
        statement.execute(
            """
            INSERT INTO public.auth_identities (
                id, normalized_email, side, local_account_id, state, ever_active, generation, revision
            )
            VALUES ('$identityId', '$email', 'system', '$userId', 'ACTIVE', TRUE,
                nextval('public.auth_directory_generation_seq'), 1)
            """.trimIndent(),
        )
        return identityId
    }

    private fun loginAt(
        targetPage: Page,
        rootUrl: String,
        email: String,
        password: String,
        totpSecret: String,
    ) {
        targetPage.navigate("$rootUrl/login")
        targetPage.fill("#login-email", email)
        targetPage.fill("#login-password", password)
        targetPage.click("form button[type=submit]")
        targetPage.waitForURL { url -> URI(url).path != "/login" || !URI(url).query.isNullOrBlank() }
        if (URI(targetPage.url()).path == "/auth/mfa/challenge") {
            val code = BrowserSuite.totpCode(totpSecret, System.currentTimeMillis() / 30_000L)
            targetPage.fill("#mfa-challenge-code", code)
            targetPage.click("form[action='/auth/mfa/challenge'] button[type=submit]")
        }
        targetPage.waitForURL { url -> !URI(url).path.startsWith("/auth/") && URI(url).path != "/login" }
    }

    private companion object {
        const val ACTIVITY_ALIAS = "DATAPIPELINES_UI_ACTIVELY_DEVELOPED_DAYS"
        val DRAFTS =
            listOf(
                Draft("pipelines", "pipeline_versions", "pipeline_id", """'{"nodes":[]}'::jsonb""", owner = "owner_id"),
                Draft(
                    "templates",
                    "template_versions",
                    "template_id",
                    "'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, 'SELECT 1'",
                    columns = "engine, dialect, is_library, imports_json, body",
                ),
                Draft(
                    "dashboards",
                    "dashboard_versions",
                    "dashboard_id",
                    """'{"display_name":"Editor","visualizations":[],"layout":{}}'::jsonb""",
                ),
                Draft(
                    "visualizations",
                    "visualization_versions",
                    "visualization_id",
                    """'{"display_name":"Editor","renderer":{"kind":"table","version":"1"},"inputs":{},"config":{},"bindings":{}}'""" +
                        "::jsonb",
                ),
                Draft(
                    "parameter_sets",
                    "parameter_set_versions",
                    "parameter_set_id",
                    """'{"display_name":"Editor","parameters":[]}'::jsonb""",
                ),
            )
    }
}
