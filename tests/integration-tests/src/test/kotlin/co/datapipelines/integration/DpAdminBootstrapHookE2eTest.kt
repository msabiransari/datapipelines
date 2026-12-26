package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import java.lang.reflect.Proxy
import java.sql.DriverManager
import java.util.UUID

/**
 * End-to-end proofs for `dp-admin mfa-bootstrap` hook invocation and in-transaction target
 * revalidation (#1237 r9 C10a, C10b), kept beside [DpAdminCliE2eTest] to stay within class size
 * limits without suppressing detekt.
 */
class DpAdminBootstrapHookE2eTest {
    @Test
    fun `dp-admin mfa-bootstrap invokes MfaFactorResetHook beans from its context (#1237 r9 C10a)`() {
        val db = SharedE2e.scratchDatabase("dp_admin_hook_1237")
        DpAdminCli.migrateWithSplitLogins(db)
        val memberId = insertUser(db, "hook@cli.test", isAdmin = false)
        addDefaultMembership(db, memberId)
        val hookCalls = mutableListOf<Pair<UUID, Int>>()
        val hookInterface = Class.forName("co.datapipelines.auth.MfaFactorResetHook")
        val hookProxy =
            Proxy.newProxyInstance(hookInterface.classLoader, arrayOf(hookInterface)) { _, method, args ->
                if (method.name == "onFactorReset") {
                    hookCalls += (args[0] as UUID) to (args[1] as Int)
                }
                null
            }
        val initializer =
            ApplicationContextInitializer<ConfigurableApplicationContext> { ctx ->
                ctx.beanFactory.registerSingleton("testRecordingResetHook", hookProxy)
            }

        val res =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--member", memberId.toString()),
                db = db,
                extraProps = mapOf("datapipelines.db.encryption-key" to E2eSession.newSecret()),
                extraInitializers = listOf(initializer),
            )

        res.exitCode shouldBe 0
        E2eMfa.assertRedactedNotBlank(res.stdout.trim(), "bootstrap stdout")
        hookCalls shouldBe listOf(memberId to 1)
    }

    @Test
    fun `dp-admin mfa-bootstrap revalidates target inside the issuing transaction and refuses stale targets (#1237 r9 C10b)`() {
        val db = SharedE2e.scratchDatabase("dp_admin_revalidate_1237")
        DpAdminCli.migrateWithSplitLogins(db)
        val encKey = E2eSession.newSecret()

        assertStaleMemberRefused(db, encKey, "deact@cli.test") { id ->
            sql(db, "UPDATE public.users SET is_active = FALSE WHERE id = '$id'")
        }
        assertStaleMemberRefused(db, encKey, "removed@cli.test") { id ->
            sql(db, "DELETE FROM public.workspace_members WHERE user_id = '$id'")
        }

        val demotedAdminId = insertUser(db, "demoted-admin@cli.test", isAdmin = true)
        E2eMfa.seedActiveFactorForEmail(db.jdbcUrl, db.username, db.password, "demoted-admin@cli.test", encKey)
        val resDemoted =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--bootstrap-admin"),
                db = db,
                extraProps =
                    mapOf(
                        "datapipelines.db.encryption-key" to encKey,
                        "datapipelines.auth.bootstrap-admin-email" to "demoted-admin@cli.test",
                    ),
                beforeIssue = { sql(db, "UPDATE public.users SET is_admin = FALSE WHERE id = '$demotedAdminId'") },
            )
        resDemoted.exitCode shouldBe 1
        E2eMfa.assertRedactedEmpty(resDemoted.stdout, "demoted member bootstrap stdout")
        countOpenAuthorizations(db, demotedAdminId) shouldBe 0
        readEpoch(db, demotedAdminId) shouldBe 1
    }

    private fun assertStaleMemberRefused(
        db: SharedE2e.SharedPostgresRef,
        encKey: String,
        email: String,
        mutateBeforeIssue: (UUID) -> Unit,
    ) {
        val memberId = insertUser(db, email, isAdmin = false)
        addDefaultMembership(db, memberId)
        E2eMfa.seedActiveFactorForEmail(db.jdbcUrl, db.username, db.password, email, encKey)
        val res =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--member", memberId.toString()),
                db = db,
                extraProps = mapOf("datapipelines.db.encryption-key" to encKey),
                beforeIssue = { mutateBeforeIssue(memberId) },
            )
        res.exitCode shouldBe 1
        E2eMfa.assertRedactedEmpty(res.stdout, "bootstrap stdout")
        countOpenAuthorizations(db, memberId) shouldBe 0
        readEpoch(db, memberId) shouldBe 1
    }

    private fun insertUser(
        db: SharedE2e.SharedPostgresRef,
        email: String,
        isAdmin: Boolean,
    ): UUID {
        val id = UUID.randomUUID()
        sql(
            db,
            SharedE2e.withHumanDirectory(
                "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                    "VALUES ('$id', '$email', 'CLI User', 'local', '$email', TRUE, $isAdmin, 'human')",
            ),
        )
        return id
    }

    private fun addDefaultMembership(
        db: SharedE2e.SharedPostgresRef,
        memberId: UUID,
    ) {
        sql(
            db,
            "INSERT INTO public.workspace_members (workspace_id, user_id, role) " +
                "VALUES ('defa0000-0000-0000-0000-000000000001', '$memberId', 'viewer') " +
                "ON CONFLICT (workspace_id, user_id) DO NOTHING",
        )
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

    private fun readEpoch(
        db: SharedE2e.SharedPostgresRef,
        memberId: UUID,
    ): Int =
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT epoch FROM public.member_authenticators WHERE member_id = '$memberId'").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun sql(
        db: SharedE2e.SharedPostgresRef,
        statement: String,
    ) {
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c -> c.createStatement().use { it.execute(statement) } }
    }
}
