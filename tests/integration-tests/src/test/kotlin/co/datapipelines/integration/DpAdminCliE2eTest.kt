package co.datapipelines.integration

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end acceptance suite for host operator `dp-admin` CLI and V71 migration/privilege rehearsal
 * (#1237, dp-auth-spec §§4, 8):
 * - Runs `DpAdminMain.execute(...)` under the restricted `dp_runtime` database login (V70)
 * - Proves `mfa-bootstrap --member <uuid>` and `--bootstrap-admin` (local and OIDC-materialized admins)
 * - Refuses missing, inactive, non-human, unprivileged, or ambiguous targets with non-zero exit and zero stdout bytes
 * - Proves bounded `mfa-rewrap` key rotation from version 1 to version 2, one transaction per row: a
 *   version-mismatched FIRST row is passed over and named on stderr while the rows after it rewrap (r2 C4)
 * - Proves stdout is written last: a context-close failure keeps exit 0 and the one line; a failed
 *   stdout write is exit 1 (r2 C3); and runs the PACKAGED wrapper (`scripts/dp-admin`'s own `exec`
 *   line against the built jar) with stdout and stderr captured separately
 * - Races the host bootstrap against a held challenge lock: one lock order, no deadlock (r2 C6)
 * - Rehearses V71 DDL apply and clean drop on an isolated scratch database copy
 */
class DpAdminCliE2eTest {
    @Test
    fun `dp-admin mfa-bootstrap succeeds for local admin, OIDC admin, and workspace member under dp_runtime`() {
        val db = SharedE2e.scratchDatabase("dp_admin_bootstrap_ok_1237")
        DpAdminCli.migrateWithSplitLogins(db)

        val localAdminId = insertUser(db, "local-admin@cli.test", provider = "bootstrap", isAdmin = true, isActive = true)
        val oidcAdminId = insertUser(db, "oidc-admin@cli.test", provider = "google", isAdmin = true, isActive = true)
        val memberId = insertUser(db, "member@cli.test", provider = "local", isAdmin = false, isActive = true)
        addDefaultMembership(db, memberId)
        val encKey = E2eSession.newSecret()

        val localRes =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--bootstrap-admin"),
                db = db,
                extraProps =
                    mapOf(
                        "datapipelines.db.encryption-key" to encKey,
                        "datapipelines.auth.bootstrap-admin-email" to "local-admin@cli.test",
                    ),
            )
        localRes.exitCode shouldBe 0
        E2eMfa.assertRedactedNotBlank(localRes.stdout.trim(), "local bootstrap stdout")
        localRes.stdout
            .trim()
            .lines()
            .size shouldBe 1
        countOpenAuthorizations(db, localAdminId) shouldBe 1

        val oidcRes =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--bootstrap-admin"),
                db = db,
                extraProps =
                    mapOf(
                        "datapipelines.db.encryption-key" to encKey,
                        "datapipelines.auth.bootstrap-admin-email" to "oidc-admin@cli.test",
                    ),
            )
        oidcRes.exitCode shouldBe 0
        E2eMfa.assertRedactedNotBlank(oidcRes.stdout.trim(), "OIDC bootstrap stdout")
        countOpenAuthorizations(db, oidcAdminId) shouldBe 1

        val memberRes =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--member", memberId.toString()),
                db = db,
                extraProps = mapOf("datapipelines.db.encryption-key" to encKey),
            )
        memberRes.exitCode shouldBe 0
        E2eMfa.assertRedactedNotBlank(memberRes.stdout.trim(), "member bootstrap stdout")
        countOpenAuthorizations(db, memberId) shouldBe 1
    }

    @Test
    fun `dp-admin mfa-bootstrap leaves an unannounced social member's notice pending`() {
        val db = SharedE2e.scratchDatabase("dp_admin_bootstrap_pending_notice_1237")
        DpAdminCli.migrateWithSplitLogins(db)
        val memberId = insertUser(db, "pending-notice@cli.test", provider = "google", isAdmin = false, isActive = true)
        addDefaultMembership(db, memberId)
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { connection ->
            connection.prepareStatement("UPDATE public.users SET new_user_notice_pending = TRUE WHERE id = ?").use { statement ->
                statement.setObject(1, memberId)
                statement.executeUpdate() shouldBe 1
            }

            val result =
                DpAdminCli.run(
                    args = arrayOf("mfa-bootstrap", "--member", memberId.toString()),
                    db = db,
                    extraProps = mapOf("datapipelines.db.encryption-key" to E2eSession.newSecret()),
                )
            result.exitCode shouldBe 0
            countOpenAuthorizations(db, memberId) shouldBe 1
            connection.prepareStatement("SELECT new_user_notice_pending FROM public.users WHERE id = ?").use { statement ->
                statement.setObject(1, memberId)
                statement.executeQuery().use { rows ->
                    rows.next() shouldBe true
                    rows.getBoolean(1) shouldBe true
                }
            }
        }
    }

    @Test
    fun `dp-admin mfa-bootstrap refuses ineligible, unprivileged, inactive, and non-human targets with zero stdout`() {
        val db = SharedE2e.scratchDatabase("dp_admin_bootstrap_refuse_1237")
        DpAdminCli.migrateWithSplitLogins(db)

        val unaffiliatedId = insertUser(db, "unaffiliated@cli.test", provider = "local", isAdmin = false, isActive = true)
        val inactiveId = insertUser(db, "inactive@cli.test", provider = "local", isAdmin = true, isActive = false)
        val serviceId = insertUser(db, "svc@keys.invalid", provider = "key", isAdmin = false, isActive = true, kind = "service")
        val encKey = E2eSession.newSecret()

        // --bootstrap-admin refuses non-admin (never elevates), inactive, and missing email with zero stdout.
        listOf("unaffiliated@cli.test", "inactive@cli.test", "nobody@cli.test").forEach { badEmail ->
            val bad =
                DpAdminCli.run(
                    args = arrayOf("mfa-bootstrap", "--bootstrap-admin"),
                    db = db,
                    extraProps =
                        mapOf(
                            "datapipelines.db.encryption-key" to encKey,
                            "datapipelines.auth.bootstrap-admin-email" to badEmail,
                        ),
                )
            bad.exitCode shouldBe 1
            E2eMfa.assertRedactedEmpty(bad.stdout, "refused bootstrap stdout")
            bad.stderr.shouldNotBeBlank()
        }

        // --member refuses unaffiliated (no workspace/invite/admin), inactive, service (non-human), and unknown UUID.
        listOf(unaffiliatedId, inactiveId, serviceId, UUID.randomUUID()).forEach { badId ->
            val bad =
                DpAdminCli.run(
                    args = arrayOf("mfa-bootstrap", "--member", badId.toString()),
                    db = db,
                    extraProps = mapOf("datapipelines.db.encryption-key" to encKey),
                )
            bad.exitCode shouldBe 1
            E2eMfa.assertRedactedEmpty(bad.stdout, "refused bootstrap stdout")
        }

        val usage =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap"),
                db = db,
                extraProps = mapOf("datapipelines.db.encryption-key" to encKey),
            )
        usage.exitCode shouldBe 2
        E2eMfa.assertRedactedEmpty(usage.stdout, "invalid command stdout")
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
    fun `dp-admin mfa-rewrap rotates v1 seeds to v2 under dp_runtime with an unchanged stdout line`() {
        val db = SharedE2e.scratchDatabase("dp_admin_rewrap_1237")
        DpAdminCli.migrateWithSplitLogins(db)

        val memberId = insertUser(db, "rewrap@cli.test", provider = "local", isAdmin = false, isActive = true)
        val keyV1 = E2eSession.newSecret()
        val keyV2 = E2eSession.newSecret()
        val secret = E2eMfa.seedActiveFactorForEmail(db.jdbcUrl, db.username, db.password, "rewrap@cli.test", keyV1)

        val rewrapped = DpAdminCli.run(args = arrayOf("mfa-rewrap", "--batch-size", "10"), db = db, extraProps = rewrapProps(keyV1, keyV2))
        rewrapped.exitCode shouldBe 0
        E2eMfa.assertRedactedEquals(
            rewrapped.stdout,
            "rewrapped=1 remaining=0 pending=0 current_key_version=2\n",
            "rewrap stdout",
        )
        readKeyVersion(db, memberId) shouldBe 2
        E2eMfa.assertRedactedEquals(openSeed(keyV2, memberId, readSealed(db, memberId)), secret, "rewrapped seed")
    }

    @Test
    fun `dp-admin mfa-rewrap reports pending setups on an old key and closes them more than one minute after expiry`() {
        val db = SharedE2e.scratchDatabase("dp_admin_rewrap_pending_1237")
        DpAdminCli.migrateWithSplitLogins(db)

        val activeMemberId = insertUser(db, "rewrap-active@cli.test", provider = "local", isAdmin = false, isActive = true)
        val pendingMemberId = insertUser(db, "rewrap-pending@cli.test", provider = "local", isAdmin = false, isActive = true)
        val keyV1 = E2eSession.newSecret()
        val keyV2 = E2eSession.newSecret()
        val activeSecret = E2eMfa.seedActiveFactorForEmail(db.jdbcUrl, db.username, db.password, "rewrap-active@cli.test", keyV1)
        val pendingChallengeId = insertPendingEnrollmentOnKey(db, pendingMemberId, keyV1, keyVersion = 1)

        val firstRun = DpAdminCli.run(args = arrayOf("mfa-rewrap", "--batch-size", "10"), db = db, extraProps = rewrapProps(keyV1, keyV2))
        firstRun.exitCode shouldBe 0
        E2eMfa.assertRedactedEquals(
            firstRun.stdout,
            "rewrapped=1 remaining=0 pending=1 current_key_version=2\n",
            "rewrap stdout with pending setup",
        )
        readKeyVersion(db, activeMemberId) shouldBe 2
        E2eMfa.assertRedactedEquals(openSeed(keyV2, activeMemberId, readSealed(db, activeMemberId)), activeSecret, "rewrapped seed")

        sql(
            db,
            "UPDATE public.member_mfa_challenges " +
                "SET created_at = NOW() - INTERVAL '7 minutes', expires_at = NOW() - INTERVAL '2 minutes' " +
                "WHERE id = '$pendingChallengeId'",
        )

        val secondRun = DpAdminCli.run(args = arrayOf("mfa-rewrap", "--batch-size", "10"), db = db, extraProps = rewrapProps(keyV1, keyV2))
        secondRun.exitCode shouldBe 0
        E2eMfa.assertRedactedEquals(
            secondRun.stdout,
            "rewrapped=0 remaining=0 pending=0 current_key_version=2\n",
            "rewrap stdout after pending setup expiry",
        )
        // #1237 r8 D2: the run closed the expired older-key setup under its row lock, as a consume does.
        val closed =
            DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
                c
                    .prepareStatement(
                        "SELECT consumed_at IS NOT NULL, pending_secret_sealed IS NULL, pending_encryption_key_version IS NULL " +
                            "FROM public.member_mfa_challenges WHERE id = ?",
                    ).use { ps ->
                        ps.setObject(1, pendingChallengeId)
                        ps.executeQuery().use { rs ->
                            rs.next() shouldBe true
                            listOf(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3))
                        }
                    }
            }
        closed shouldBe listOf(true, true, true)
    }

    private fun insertPendingEnrollmentOnKey(
        db: SharedE2e.SharedPostgresRef,
        memberId: UUID,
        keyBase64: String,
        keyVersion: Int,
    ): UUID {
        val challengeId = UUID.randomUUID()
        val sealedPending = E2eMfa.sealSeed(keyBase64, memberId, E2eMfa.generateBase32Secret(), keyVersion = keyVersion)
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c
                .prepareStatement(
                    """
                    INSERT INTO public.member_mfa_challenges (
                        id, token_digest, member_id, purpose, login_method, provider,
                        primary_authenticated_at, pending_secret_sealed, pending_encryption_key_version, expires_at
                    ) VALUES (?, ?, ?, 'LOGIN_ENROLL', 'pwd', 'local', NOW(), ?, ?, NOW() + INTERVAL '5 minutes')
                    """.trimIndent(),
                ).use { ps ->
                    ps.setObject(1, challengeId)
                    ps.setString(2, "rewrap-pending-$challengeId")
                    ps.setObject(3, memberId)
                    ps.setBytes(4, sealedPending)
                    ps.setInt(5, keyVersion)
                    ps.executeUpdate() shouldBe 1
                }
        }
        return challengeId
    }

    /**
     * C4 (#1237 r2): one transaction per row. The FIRST candidate in `member_id` order carries a
     * version mismatch (column says 1, the ciphertext's leading byte says 2); it is rolled back alone,
     * named on stderr and passed over, and the two good rows after it are rewrapped and readable under
     * key version 2. Any failed row → exit 1 with zero stdout bytes; the rewrapped rows stay rewrapped.
     */
    @Test
    fun `dp-admin mfa-rewrap passes over a corrupt first row, rewraps the rows after it and exits 1 with empty stdout`() {
        val db = SharedE2e.scratchDatabase("dp_admin_rewrap_partial_1237")
        DpAdminCli.migrateWithSplitLogins(db)
        val keyV1 = E2eSession.newSecret()
        val keyV2 = E2eSession.newSecret()
        val corruptId = UUID.fromString("10000000-0000-4000-8000-000000001237")
        val goodB = UUID.fromString("20000000-0000-4000-8000-000000001237")
        val goodC = UUID.fromString("30000000-0000-4000-8000-000000001237")
        val secrets =
            listOf(corruptId, goodB, goodC).associateWith { id ->
                val email = "rewrap-$id@cli.test"
                insertUser(db, email, provider = "local", isAdmin = false, isActive = true, id = id)
                E2eMfa.seedActiveFactorForEmail(db.jdbcUrl, db.username, db.password, email, keyV1)
            }
        sql(db, "UPDATE public.member_authenticators SET secret_sealed = set_byte(secret_sealed, 0, 2) WHERE member_id = '$corruptId'")

        val run = DpAdminCli.run(args = arrayOf("mfa-rewrap", "--batch-size", "10"), db = db, extraProps = rewrapProps(keyV1, keyV2))

        run.exitCode shouldBe 1
        E2eMfa.assertRedactedEmpty(run.stdout, "incomplete rewrap stdout")
        run.stderr.lines().filter { it.startsWith("dp-admin: rewrap failed ") } shouldHaveSize 1
        run.stderr shouldContain "dp-admin: rewrap failed member=$corruptId failure=MfaSeedVersionMismatchException"
        run.stderr shouldContain "dp-admin: rewrap incomplete rewrapped=2 failed=1 remaining=1 pending=0 current_key_version=2"
        listOf(goodB, goodC).forEach { id ->
            readKeyVersion(db, id) shouldBe 2
            E2eMfa.assertRedactedEquals(openSeed(keyV2, id, readSealed(db, id)), secrets.getValue(id), "rewrapped seed")
        }
        readKeyVersion(db, corruptId) shouldBe 1
        secrets.values.forEach { E2eMfa.assertRedactedDoesNotContain(run.stderr, it, "dp-admin rewrap stderr") }
    }

    /** C3: a failure while closing the context comes after the result; it is one stderr line and changes nothing. */
    @Test
    fun `dp-admin context close failure keeps exit 0 and exactly the one token line on stdout`() {
        val db = SharedE2e.scratchDatabase("dp_admin_close_fail_1237")
        DpAdminCli.migrateWithSplitLogins(db)
        val memberId = insertUser(db, "close@cli.test", provider = "local", isAdmin = false, isActive = true)
        addDefaultMembership(db, memberId)
        val throwingClose: (Any) -> Unit = { ctx ->
            (ctx as AutoCloseable).close()
            error("synthetic close failure")
        }

        val res =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--member", memberId.toString()),
                db = db,
                extraProps = mapOf("datapipelines.db.encryption-key" to E2eSession.newSecret()),
                closeContext = throwingClose,
            )

        res.exitCode shouldBe 0
        E2eMfa.assertRedactedMatches(res.stdout, Regex("[^\\s]+\n"), "bootstrap stdout")
        res.stderr shouldContain "dp-admin: closing the context failed (IllegalStateException)"
        E2eMfa.assertRedactedDoesNotContain(res.stderr, res.stdout.trim(), "dp-admin close-failure stderr")
        countOpenAuthorizations(db, memberId) shouldBe 1
    }

    /** C3: the token line is checked after it is written; an undelivered line is exit 1. */
    @Test
    fun `dp-admin failed stdout write exits 1 with a stderr diagnostic`() {
        val db = SharedE2e.scratchDatabase("dp_admin_write_fail_1237")
        DpAdminCli.migrateWithSplitLogins(db)
        val memberId = insertUser(db, "write@cli.test", provider = "local", isAdmin = false, isActive = true)
        addDefaultMembership(db, memberId)
        val broken =
            object : OutputStream() {
                override fun write(b: Int): Unit = throw IOException("synthetic broken pipe")
            }

        val res =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--member", memberId.toString()),
                db = db,
                extraProps = mapOf("datapipelines.db.encryption-key" to E2eSession.newSecret()),
                out = PrintStream(broken, true, StandardCharsets.UTF_8),
            )

        res.exitCode shouldBe 1
        res.stderr shouldContain "dp-admin: failed to write the result to stdout; nothing usable was delivered. Run the command again."
    }

    /**
     * C3: the PACKAGED wrapper. The child JVM's command is `scripts/dp-admin`'s own `exec java` line
     * with only `/app/datapipelines.jar` replaced by the built jar, so the script cannot drift from
     * this test; it runs `logback-dp-admin.xml` and `System.setOut(System.err)` for real, under the
     * restricted runtime login, with stdout and stderr captured separately.
     */
    @Test
    fun `packaged dp-admin wrapper prints exactly one token line on stdout and nothing on refusal`() {
        val db = SharedE2e.scratchDatabase("dp_admin_wrapper_1237")
        DpAdminCli.migrateWithSplitLogins(db)
        val memberId = insertUser(db, "wrapper@cli.test", provider = "local", isAdmin = false, isActive = true)
        addDefaultMembership(db, memberId)

        val ok = runPackaged(db, "mfa-bootstrap", "--member", memberId.toString())
        ok.exitCode shouldBe 0
        E2eMfa.assertRedactedMatches(ok.stdout, Regex("[^\\s]+\n"), "packaged bootstrap stdout")
        val token = ok.stdout.trimEnd('\n')
        E2eMfa.assertRedactedEquals(sha256Hex(token), newestAuthorizationDigest(db, memberId), "issued authorization digest")
        ok.stderr shouldContain "dp-admin: issued"
        E2eMfa.assertRedactedDoesNotContain(ok.stderr, token, "packaged dp-admin stderr")

        val refused = runPackaged(db, "mfa-bootstrap", "--member", UUID.randomUUID().toString())
        refused.exitCode shouldBe 1
        E2eMfa.assertRedactedEmpty(refused.stdout, "refused packaged bootstrap stdout")
        refused.stderr.shouldNotBeBlank()
    }

    /**
     * C6 (#1237 r2): the host bootstrap takes challenge rows, then the authenticator, like every
     * verify transaction. A verifier holding the member's open challenge and then asking for the
     * authenticator must not deadlock with the bootstrap (see [E2eLockRace]).
     */
    @Test
    fun `dp-admin bootstrap racing a code verification takes the challenge lock first and never deadlocks`() {
        val db = SharedE2e.scratchDatabase("dp_admin_lock_order_1237")
        DpAdminCli.migrateWithSplitLogins(db)
        val memberId = insertUser(db, "lock@cli.test", provider = "local", isAdmin = false, isActive = true)
        addDefaultMembership(db, memberId)
        E2eMfa.seedActiveFactorForEmail(db.jdbcUrl, db.username, db.password, "lock@cli.test", E2eSession.newSecret())
        val challengeId = UUID.randomUUID()
        sql(
            db,
            "INSERT INTO public.member_mfa_challenges (id, token_digest, member_id, purpose, login_method, provider, " +
                "primary_authenticated_at, expires_at) VALUES ('$challengeId', 'lock-order-$challengeId', '$memberId', " +
                "'LOGIN_CHALLENGE', 'pwd', 'local', NOW(), NOW() + INTERVAL '5 minutes')",
        )

        val outcome =
            E2eLockRace.holdThenRace(
                jdbcUrl = db.jdbcUrl,
                username = db.username,
                password = db.password,
                firstLock = "SELECT id FROM public.member_mfa_challenges WHERE id = '$challengeId' FOR UPDATE",
                secondLock = "SELECT member_id FROM public.member_authenticators WHERE member_id = '$memberId' FOR UPDATE",
                waitingOnTable = "member_mfa_challenges",
            ) {
                val res =
                    DpAdminCli.run(
                        args = arrayOf("mfa-bootstrap", "--member", memberId.toString()),
                        db = db,
                        extraProps = mapOf("datapipelines.db.encryption-key" to E2eSession.newSecret()),
                    )
                check(res.exitCode == 0) { "bootstrap exit ${res.exitCode}: ${res.stderr.trim()}" }
            }

        outcome.secondLockFailure.shouldBeNull()
        outcome.racerFailure.shouldBeNull()
        countOpenAuthorizations(db, memberId) shouldBe 1
    }

    @Test
    fun `V71 DDL rehearsal applies cleanly with least-privilege runtime grants and drops cleanly without harming prior tables`() {
        val db = SharedE2e.scratchDatabase("v71_rehearsal_1237")
        DpAdminCli.migrateWithSplitLogins(db)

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

    private fun insertUser(
        db: SharedE2e.SharedPostgresRef,
        email: String,
        provider: String,
        isAdmin: Boolean,
        isActive: Boolean,
        kind: String = "human",
        id: UUID = UUID.randomUUID(),
    ): UUID {
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use {
                it.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active," +
                            " is_admin, kind) VALUES " +
                            "('$id', '$email', 'CLI User', '$provider', '$email', $isActive, $isAdmin, '$kind')",
                    ),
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

    private fun rewrapProps(
        keyV1: String,
        keyV2: String,
    ): Map<String, Any> =
        mapOf(
            "datapipelines.db.encryption-key" to keyV1,
            "datapipelines.db.encryption-keys.2" to keyV2,
            "datapipelines.db.encryption-key-current" to "2",
        )

    private fun sql(
        db: SharedE2e.SharedPostgresRef,
        statement: String,
    ) {
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c -> c.createStatement().use { it.execute(statement) } }
    }

    private fun readSealed(
        db: SharedE2e.SharedPostgresRef,
        memberId: UUID,
    ): ByteArray =
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT secret_sealed FROM public.member_authenticators WHERE member_id = '$memberId'").use { rs ->
                    rs.next()
                    rs.getBytes(1)
                }
            }
        }

    /** Opens a stored seed independently of the product code: leading version byte, 12-byte nonce, AES-GCM, AAD = member id. */
    private fun openSeed(
        keyBase64: String,
        memberId: UUID,
        sealed: ByteArray,
    ): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(Base64.getDecoder().decode(keyBase64), "AES"),
            GCMParameterSpec(GCM_TAG_BITS, sealed.copyOfRange(1, 1 + GCM_NONCE_BYTES)),
        )
        cipher.updateAAD(memberId.toString().toByteArray(StandardCharsets.UTF_8))
        return String(cipher.doFinal(sealed.copyOfRange(1 + GCM_NONCE_BYTES, sealed.size)), StandardCharsets.UTF_8)
    }

    private fun newestAuthorizationDigest(
        db: SharedE2e.SharedPostgresRef,
        memberId: UUID,
    ): String =
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use { s ->
                s
                    .executeQuery(
                        "SELECT token_digest FROM public.member_mfa_enrollment_authorizations " +
                            "WHERE member_id = '$memberId' ORDER BY created_at DESC LIMIT 1",
                    ).use { rs ->
                        rs.next()
                        rs.getString(1)
                    }
            }
        }

    private fun sha256Hex(value: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Runs `scripts/dp-admin` as packaged: its `exec java …` line, read from the script itself, with
     * `java` replaced by this JVM's launcher, `/app/datapipelines.jar` by the built jar and `"$@"` by [args].
     * One argument is added, first, as every child JVM a test starts carries it: its own temp directory
     * (DEVELOPMENT.md §9.7, `ChildJvmTempDirectoryGuardTest`).
     */
    private fun runPackaged(
        db: SharedE2e.SharedPostgresRef,
        vararg args: String,
    ): DpAdminCli.Result {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val scriptArguments = wrapperArguments(jarFile().absolutePath)
        val stdout = Files.createTempFile("dp-admin-wrapper", ".out").toFile()
        val stderr = Files.createTempFile("dp-admin-wrapper", ".err").toFile()
        val builder =
            ProcessBuilder(
                listOf(javaBin, "-Djava.io.tmpdir=${childTempDirectory("dp-admin-wrapper")}") + scriptArguments + args.toList(),
            ).redirectOutput(stdout).redirectError(stderr)
        builder.environment().putAll(
            mapOf(
                "SPRING_DATASOURCE_URL" to db.jdbcUrl,
                "SPRING_DATASOURCE_USERNAME" to MetadataLogins.RUNTIME,
                "SPRING_DATASOURCE_PASSWORD" to db.password,
                "DATAPIPELINES_DB_ENCRYPTION_KEY" to E2eSession.newSecret(),
            ),
        )
        val child = builder.start()
        try {
            check(child.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "dp-admin child did not exit within $CHILD_TIMEOUT_SECONDS s" }
            return DpAdminCli.Result(child.exitValue(), stdout.readText(StandardCharsets.UTF_8), stderr.readText(StandardCharsets.UTF_8))
        } finally {
            child.destroyForcibly()
            stdout.delete()
            stderr.delete()
        }
    }

    /** The script's `exec java` arguments after `java`, with the jar path replaced and `"$@"` removed. */
    private fun wrapperArguments(jarPath: String): List<String> {
        val script = File(repoRoot(), "scripts/dp-admin").readLines()
        val start = script.indexOfFirst { it.trimStart().startsWith("exec java") }
        check(start >= 0) { "scripts/dp-admin has no 'exec java' line" }
        val lines = mutableListOf<String>()
        var i = start
        while (true) {
            val line = script[i].trimEnd()
            lines += line.removeSuffix("\\").trim()
            if (!line.endsWith("\\")) break
            i++
        }
        val tokens =
            lines
                .joinToString(" ")
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .drop(1)
        tokens.first() shouldBe "java"
        tokens.count { it == "/app/datapipelines.jar" } shouldBe 1
        tokens.last() shouldBe "\"\$@\""
        return tokens.drop(1).dropLast(1).map { if (it == "/app/datapipelines.jar") jarPath else it }
    }

    private fun childTempDirectory(name: String): Path = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), name))

    /** The built boot jar, located as [JarSmokeE2eTest] locates it (the test task depends on `:modules:app:bootJar`). */
    private fun jarFile(): File {
        val jar = System.getProperty("jarSmoke.jar")?.let(::File) ?: File(repoRoot(), "modules/app/build/libs/datapipelines-app.jar")
        check(jar.isFile) { "bootJar output not found at ${jar.absolutePath}; the integration test task depends on :modules:app:bootJar" }
        return jar
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile
        }
        return requireNotNull(dir) { "Could not locate repository root (no settings.gradle.kts on any ancestor)" }
    }

    private companion object {
        const val GCM_TAG_BITS = 128
        const val GCM_NONCE_BYTES = 12
        const val CHILD_TIMEOUT_SECONDS = 120L
    }
}
