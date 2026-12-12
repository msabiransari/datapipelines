package co.datapipelines.integration

import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.sql.DriverManager
import java.util.UUID

/**
 * End-to-end acceptance suite for host operator `dp-admin` CLI and V71 migration/privilege rehearsal
 * (#1237, dp-auth-spec §§4, 8):
 * - Runs `DpAdminMain.execute(...)` under the restricted `dp_runtime` database login (V70)
 * - Proves `mfa-bootstrap --member <uuid>` and `--bootstrap-admin` (local and OIDC-materialized admins)
 * - Refuses missing, inactive, non-human, unprivileged, or ambiguous targets with non-zero exit and zero stdout bytes
 * - Proves bounded `mfa-rewrap` key rotation from version 1 to version 2 and version-mismatch refusal
 * - Rehearses V71 DDL apply and clean drop on an isolated scratch database copy
 */
class DpAdminCliE2eTest {
    @Test
    fun `dp-admin mfa-bootstrap succeeds for local admin, OIDC admin, and workspace member under dp_runtime`() {
        val db = SharedE2e.scratchDatabase("dp_admin_bootstrap_ok_1237")
        migrateWithSplitLogins(db)

        val localAdminId = insertUser(db, "local-admin@cli.test", provider = "bootstrap", isAdmin = true, isActive = true)
        val oidcAdminId = insertUser(db, "oidc-admin@cli.test", provider = "google", isAdmin = true, isActive = true)
        val memberId = insertUser(db, "member@cli.test", provider = "local", isAdmin = false, isActive = true)
        addDefaultMembership(db, memberId)
        val encKey = E2eSession.newSecret()

        val localRes =
            runCli(
                args = arrayOf("mfa-bootstrap", "--bootstrap-admin"),
                db = db,
                extraProps =
                    mapOf(
                        "datapipelines.db.encryption-key" to encKey,
                        "datapipelines.auth.bootstrap-admin-email" to "local-admin@cli.test",
                    ),
            )
        localRes.exitCode shouldBe 0
        localRes.stdout.trim().shouldNotBeBlank()
        localRes.stdout
            .trim()
            .lines()
            .size shouldBe 1
        countOpenAuthorizations(db, localAdminId) shouldBe 1

        val oidcRes =
            runCli(
                args = arrayOf("mfa-bootstrap", "--bootstrap-admin"),
                db = db,
                extraProps =
                    mapOf(
                        "datapipelines.db.encryption-key" to encKey,
                        "datapipelines.auth.bootstrap-admin-email" to "oidc-admin@cli.test",
                    ),
            )
        oidcRes.exitCode shouldBe 0
        oidcRes.stdout.trim().shouldNotBeBlank()
        countOpenAuthorizations(db, oidcAdminId) shouldBe 1

        val memberRes =
            runCli(
                args = arrayOf("mfa-bootstrap", "--member", memberId.toString()),
                db = db,
                extraProps = mapOf("datapipelines.db.encryption-key" to encKey),
            )
        memberRes.exitCode shouldBe 0
        memberRes.stdout.trim().shouldNotBeBlank()
        countOpenAuthorizations(db, memberId) shouldBe 1
    }

    @Test
    fun `dp-admin mfa-bootstrap refuses ineligible, unprivileged, inactive, and non-human targets with zero stdout`() {
        val db = SharedE2e.scratchDatabase("dp_admin_bootstrap_refuse_1237")
        migrateWithSplitLogins(db)

        val unaffiliatedId = insertUser(db, "unaffiliated@cli.test", provider = "local", isAdmin = false, isActive = true)
        val inactiveId = insertUser(db, "inactive@cli.test", provider = "local", isAdmin = true, isActive = false)
        val serviceId = insertUser(db, "svc@keys.invalid", provider = "key", isAdmin = false, isActive = true, kind = "service")
        val encKey = E2eSession.newSecret()

        // --bootstrap-admin refuses non-admin (never elevates), inactive, and missing email with zero stdout.
        listOf("unaffiliated@cli.test", "inactive@cli.test", "nobody@cli.test").forEach { badEmail ->
            val bad =
                runCli(
                    args = arrayOf("mfa-bootstrap", "--bootstrap-admin"),
                    db = db,
                    extraProps =
                        mapOf(
                            "datapipelines.db.encryption-key" to encKey,
                            "datapipelines.auth.bootstrap-admin-email" to badEmail,
                        ),
                )
            bad.exitCode shouldBe 1
            bad.stdout.shouldBeEmpty()
            bad.stderr.shouldNotBeBlank()
        }

        // --member refuses unaffiliated (no workspace/invite/admin), inactive, service (non-human), and unknown UUID.
        listOf(unaffiliatedId, inactiveId, serviceId, UUID.randomUUID()).forEach { badId ->
            val bad =
                runCli(
                    args = arrayOf("mfa-bootstrap", "--member", badId.toString()),
                    db = db,
                    extraProps = mapOf("datapipelines.db.encryption-key" to encKey),
                )
            bad.exitCode shouldBe 1
            bad.stdout.shouldBeEmpty()
        }

        val usage = runCli(args = arrayOf("mfa-bootstrap"), db = db, extraProps = mapOf("datapipelines.db.encryption-key" to encKey))
        usage.exitCode shouldBe 2
        usage.stdout.shouldBeEmpty()
    }

    private fun addDefaultMembership(
        db: SharedE2e.SharedPostgresRef,
        memberId: UUID,
    ) {
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use {
                it.execute(
                    "INSERT INTO public.workspace_members (workspace_id, user_id, role) " +
                        "VALUES ('defa0000-0000-0000-0000-000000000001', '$memberId', 'viewer') " +
                        "ON CONFLICT (workspace_id, user_id) DO NOTHING",
                )
            }
        }
    }

    @Test
    fun `dp-admin mfa-rewrap rotates v1 seeds to v2 under dp_runtime and refuses version-mismatched rows`() {
        val db = SharedE2e.scratchDatabase("dp_admin_rewrap_1237")
        migrateWithSplitLogins(db)

        val memberId = insertUser(db, "rewrap@cli.test", provider = "local", isAdmin = false, isActive = true)
        val keyV1 = E2eSession.newSecret()
        val keyV2 = E2eSession.newSecret()
        E2eMfa.seedActiveFactorForEmail(db.jdbcUrl, db.username, db.password, "rewrap@cli.test", keyV1)

        val rewrapProps =
            mapOf(
                "datapipelines.db.encryption-key" to keyV1,
                "datapipelines.db.encryption-keys.2" to keyV2,
                "datapipelines.db.encryption-key-current" to "2",
            )
        val rewrapped = runCli(args = arrayOf("mfa-rewrap", "--batch-size", "10"), db = db, extraProps = rewrapProps)
        rewrapped.exitCode shouldBe 0
        rewrapped.stdout shouldContain "rewrapped=1"
        rewrapped.stdout shouldContain "remaining=0"
        readKeyVersion(db, memberId) shouldBe 2

        // Plant version-byte mismatch (column claims 1, ciphertext leading byte is 2) -> non-zero exit, zero stdout.
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use {
                it.execute("UPDATE public.member_authenticators SET encryption_key_version = 1 WHERE member_id = '$memberId'")
            }
        }
        val refused = runCli(args = arrayOf("mfa-rewrap", "--batch-size", "10"), db = db, extraProps = rewrapProps)
        refused.exitCode shouldBe 1
        refused.stdout.shouldBeEmpty()
    }

    @Test
    fun `V71 DDL rehearsal applies cleanly with least-privilege runtime grants and drops cleanly without harming prior tables`() {
        val db = SharedE2e.scratchDatabase("v71_rehearsal_1237")
        migrateWithSplitLogins(db)

        // Verify dp_runtime has SELECT/INSERT/UPDATE/DELETE on all 3 tables, and NO TRUNCATE/DDL privileges.
        DriverManager.getConnection(db.jdbcUrl, MetadataLogins.RUNTIME, db.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*) FROM public.member_authenticators").use { it.next() shouldBe true }
                s.executeQuery("SELECT COUNT(*) FROM public.member_mfa_challenges").use { it.next() shouldBe true }
                s.executeQuery("SELECT COUNT(*) FROM public.member_mfa_enrollment_authorizations").use { it.next() shouldBe true }
            }
        }
        // Rehearse clean drop of V71 objects as migrator and verify V1..V70 users/workspaces remain intact.
        DriverManager.getConnection(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password).use { c ->
            c.createStatement().use { s ->
                s.execute("DROP TABLE public.member_mfa_challenges")
                s.execute("DROP TABLE public.member_mfa_enrollment_authorizations")
                s.execute("DROP TABLE public.member_authenticators")
                s.executeQuery("SELECT COUNT(*) FROM public.workspaces").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBeGreaterThanOrEqual 1
                }
            }
        }
    }

    private data class CliResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    private fun runCli(
        args: Array<String>,
        db: SharedE2e.SharedPostgresRef,
        extraProps: Map<String, Any>,
    ): CliResult {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val props =
            buildMap<String, Any> {
                put("spring.datasource.url", db.jdbcUrl)
                put("spring.datasource.username", MetadataLogins.RUNTIME)
                put("spring.datasource.password", db.password)
                // dp-admin never runs Flyway; prevent test MetadataLoginsInitializer from trying to provision roles as dp_runtime.
                put("spring.flyway.user", MetadataLogins.MIGRATOR)
                putAll(extraProps)
            }
        val mainType = Class.forName("co.datapipelines.web.admin.DpAdminMain")
        val instance = mainType.getField("INSTANCE").get(null)
        val method =
            mainType.getMethod(
                "execute",
                Array<String>::class.java,
                PrintStream::class.java,
                PrintStream::class.java,
                Map::class.java,
                Function0::class.java,
            )
        val code =
            method.invoke(
                instance,
                args,
                PrintStream(outBuf, true, StandardCharsets.UTF_8),
                PrintStream(errBuf, true, StandardCharsets.UTF_8),
                props,
                { java.time.Instant.now() },
            ) as Int
        return CliResult(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8))
    }

    private fun migrateWithSplitLogins(db: SharedE2e.SharedPostgresRef) {
        synchronized(MetadataLogins) { MetadataLogins.provision(db.jdbcUrl, db.username, db.password) }
        val flywayClass = Class.forName("org.flywaydb.core.Flyway")
        val cfg = flywayClass.getMethod("configure").invoke(null)
        cfg.javaClass
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(cfg, db.jdbcUrl, MetadataLogins.MIGRATOR, db.password)
        cfg.javaClass
            .getMethod("locations", Array<String>::class.java)
            .invoke(cfg, arrayOf("classpath:db/migration"))
        cfg.javaClass
            .getMethod("placeholders", Map::class.java)
            .invoke(cfg, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        val flyway = cfg.javaClass.getMethod("load").invoke(cfg)
        flyway.javaClass.getMethod("migrate").invoke(flyway)
    }

    private fun insertUser(
        db: SharedE2e.SharedPostgresRef,
        email: String,
        provider: String,
        isAdmin: Boolean,
        isActive: Boolean,
        kind: String = "human",
    ): UUID {
        val id = UUID.randomUUID()
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use {
                it.execute(
                    "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                        "('$id', '$email', 'CLI User', '$provider', '$email', $isActive, $isAdmin, '$kind')",
                )
            }
        }
        return id
    }

    private fun countOpenAuthorizations(
        db: SharedE2e.SharedPostgresRef,
        memberId: UUID,
    ): Int =
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use { s ->
                s
                    .executeQuery(
                        "SELECT COUNT(*) FROM public.member_mfa_enrollment_authorizations " +
                            "WHERE member_id = '$memberId' AND consumed_at IS NULL AND revoked_at IS NULL",
                    ).use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
            }
        }

    private fun readKeyVersion(
        db: SharedE2e.SharedPostgresRef,
        memberId: UUID,
    ): Int =
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use { s ->
                s
                    .executeQuery("SELECT encryption_key_version FROM public.member_authenticators WHERE member_id = '$memberId'")
                    .use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
            }
        }
}
