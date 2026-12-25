package co.datapipelines.browser

import co.datapipelines.integration.ConfigurationCachingProxy
import com.microsoft.playwright.Browser
import com.microsoft.playwright.Playwright
import org.testcontainers.containers.GenericContainer
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import com.microsoft.playwright.Page
import de.mkammerer.argon2.Argon2Factory
import org.testcontainers.containers.PostgreSQLContainer
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One disposable installation with a separate browser session for each actor. */
internal class ConfigurationEditorHost : AutoCloseable {
    private val postgres = PostgreSQLContainer("postgres:16-alpine")
    private val redis = GenericContainer("redis:7-alpine").withExposedPorts(6379)
    private val contexts = mutableListOf<ConfigurableApplicationContext>()
    private val processes = mutableListOf<Process>()
    private val proxies = mutableListOf<ConfigurationCachingProxy>()
    private val key = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
    private val playwright = Playwright.create()
    private val browser: Browser = playwright.chromium().launch()
    private val directory = java.nio.file.Files.createTempDirectory("editor-").toFile()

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
    ): String {
        val port = ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
        val proxy = ConfigurationCachingProxy(URI("http://127.0.0.1:$port"))
        proxies += proxy
        val output = directory.resolve("server-${processes.size}.log")
        val flags =
            listOf(
                "--server.address=127.0.0.1",
                "--server.port=$port",
                "--logging.level.root=WARN",
                "--management.server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.flyway.user=${MetadataLogins.MIGRATOR}",
                "--spring.datasource.username=${MetadataLogins.RUNTIME}",
                "--datapipelines.redis.host=${redis.host}",
                "--datapipelines.redis.port=${redis.getMappedPort(6379)}",
                "--datapipelines.redis.password=",
                "--datapipelines.auth.local.enabled=true",
                "--datapipelines.auth.base-url=${proxy.uri}",
                "--datapipelines.scheduler.enabled=false",
                "--datapipelines.posture=development",
            )
        if (fixture) {
            val args =
                flags + listOf(
                    "--spring.datasource.password=${postgres.password}",
                    "--spring.flyway.password=${postgres.password}",
                    "--datapipelines.jwt.secret=$key",
                    "--datapipelines.db.encryption-key=$key",
                )
            contexts +=
                SpringApplicationBuilder(Class.forName("co.datapipelines.DatapipelinesApplication"))
                    .initializers(ConfigurationEditorFixture.initializer(revised))
                    .registerShutdownHook(false)
                    .run(*args.toTypedArray())
            return proxy.uri.toString()
        }
        val jar = requireNotNull(System.getProperty("dp.bootJar.path"))
        val command = listOf(System.getProperty("java.home") + "/bin/java", "-Xmx1g", "-jar", jar)
        val builder = ProcessBuilder(command + flags).directory(directory).redirectErrorStream(true).redirectOutput(output)
        builder.environment().putAll(
            mapOf(
                "SPRING_FLYWAY_PASSWORD" to postgres.password,
                "SPRING_DATASOURCE_PASSWORD" to postgres.password,
                "DATAPIPELINES_JWT_SECRET" to key,
                "DATAPIPELINES_DB_ENCRYPTION_KEY" to key,
            ),
        )
        if (deployedDays != null) builder.environment()["DATAPIPELINES_UI_ACTIVELY_DEVELOPED_DAYS"] = deployedDays.toString()
        val child = builder.start()
        processes += child
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        while (child.isAlive && System.nanoTime() < deadline) {
            val ready = runCatching { proxy.uri.resolve("/ready").toURL().readText() }.isSuccess
            if (ready) return proxy.uri.toString()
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
    ): Page {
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
                if (!member) it.execute("DELETE FROM workspace_members WHERE user_id = '$id'")
            }
        }
        return guest().also { loginAt(it, base, email, password, token) }
    }

    /** The same inventory on both nodes. Only the two-day draft fits the proposed seven-day window. */
    fun seedOverview() {
        jdbc { connection ->
            val query =
                """
                WITH owner AS (
                    SELECT user_id, workspace_id FROM workspace_members JOIN users ON users.id = workspace_members.user_id
                    WHERE users.is_admin LIMIT 1
                ), draft AS (
                    INSERT INTO public.pipelines (id, workspace_id, name, display_name, owner_id)
                    SELECT gen_random_uuid(), workspace_id, 'editor/draft_' || age, 'Editor ' || age, user_id
                    FROM owner CROSS JOIN (VALUES (2), (10), (20)) days(age)
                    RETURNING id, owner_id, name
                )
                INSERT INTO public.pipeline_versions (
                    pipeline_id, version, body_json, body_hash, status, created_by, created_at, updated_at
                )
                SELECT id, 1, '{"nodes":[]}'::jsonb, md5(name), 'DRAFT', owner_id, stamp - INTERVAL '1 day', stamp
                FROM draft CROSS JOIN LATERAL (
                    SELECT now() - make_interval(days => split_part(name, '_', 2)::int) AS stamp
                ) age
                """.trimIndent()
            connection.createStatement().use { check(it.executeUpdate(query) == 3) }
        }
    }

    fun demote() {
        jdbc { db -> db.createStatement().use { it.execute("UPDATE users SET is_admin = false WHERE is_admin") } }
    }

    fun changes(): List<Int> {
        val counts = mutableListOf<Int>()
        jdbc { db ->
            db.createStatement().use { statement ->
                for (table in listOf("system_config_revisions", "system_config_commands", "system_config_settings")) {
                    statement.executeQuery("SELECT count(*) FROM public.$table").use {
                        check(it.next())
                        counts += it.getInt(1)
                    }
                }
            }
        }
        return counts
    }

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
            proxies.forEach { it.close() }
            redis.stop()
            postgres.stop()
            directory.deleteRecursively()
        }
    }

    private fun seedStandaloneAdmin(
        pg: PostgreSQLContainer<*>,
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
                st.execute(
                    """
                    INSERT INTO users (
                        id, email, display_name, provider, provider_subject,
                        password_hash, must_change_password, is_active, is_admin
                    )
                    VALUES ('$userId', '$email', 'Pair Admin', 'local', '$email', '$hash', FALSE, TRUE, TRUE)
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

}
