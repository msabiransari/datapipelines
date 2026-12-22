package co.datapipelines.auth

import co.datapipelines.logcapture.capturingLogEvents
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

/**
 * The first-admin seed (auth.md §5A.2) against a real Postgres: create-if-absent,
 * idempotent across restarts, hash form stored verbatim, plaintext form hashed and
 * never logged, and the still-pending one-time credential visible as a startup WARN.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalAdminSeederTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var users: UserRepository
    private lateinit var audit: AuditLogger
    private lateinit var userService: UserService
    private lateinit var hasher: RecordingHasher

    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(dataSource())
    }

    @BeforeEach
    fun setUp() {
        users = UserRepository(jdbc)
        audit = AuditLogger(jdbc, ObjectMapper())
        hasher = RecordingHasher()
        val ds = requireNotNull(jdbc.jdbcTemplate.dataSource)
        userService =
            UserService(
                users,
                AuthCache(AuthProperties()),
                AuthProperties(bootstrapAdminEmail = ADMIN_EMAIL),
                audit,
                sharedLoginDirectory = SharedPostgres.testDirectoryPort(ds),
            )
        SharedPostgres.ownerJdbc.execute("TRUNCATE public.auth_identity_bindings, public.auth_identities, users CASCADE")
        // The CASCADE takes `workspaces` with it (by constraint, not data); both go back (#146).
        DefaultWorkspaceFixture.ensure(jdbc)
        SharedPostgres.ownerJdbc.execute("TRUNCATE audit_log")
    }

    private fun seeder(
        enabled: Boolean = true,
        hash: String? = null,
        plaintext: String? = null,
        adminEmail: String? = ADMIN_EMAIL,
    ) = LocalAdminSeeder(
        users,
        userService,
        hasher,
        AuthProperties(
            bootstrapAdminEmail = adminEmail,
            local = AuthProperties.Local(enabled = enabled, bootstrapPasswordHash = hash, bootstrapPassword = plaintext),
        ),
        audit,
        transactionManager =
            org.springframework.jdbc.datasource
                .DataSourceTransactionManager(requireNotNull(jdbc.jdbcTemplate.dataSource)),
    )

    @Test
    fun `local disabled or no seed keys seeds nothing`() {
        seeder(enabled = false, plaintext = SEED_PASSWORD).seedIfConfigured()
        seeder(enabled = true).seedIfConfigured()

        users.findByEmail(ADMIN_EMAIL).shouldBeNull()
        hasher.hashCalls shouldBe 0
    }

    @Test
    fun `a plaintext seed creates the admin with a hashed one-time credential and both audit rows`() {
        seeder(plaintext = SEED_PASSWORD).seedIfConfigured()

        val user = users.findByEmail(ADMIN_EMAIL).shouldNotBeNull()
        user.isAdmin.shouldBeTrue()
        user.provider shouldBe UserService.BOOTSTRAP_PROVIDER
        user.mustChangePassword.shouldBeTrue()
        val credential = users.findLocalCredential(ADMIN_EMAIL).shouldNotBeNull()
        // Hashed with the SecretHasher — never the plaintext itself, and it verifies.
        credential.passwordHash shouldBe "hash:$SEED_PASSWORD"
        hasher.hashCalls shouldBe 1
        auditEvents("auth.user.admin_granted") shouldBe 1
        auditEvents("auth.password.seeded") shouldBe 1
    }

    @Test
    fun `a pre-computed hash is stored verbatim - the server never sees the plaintext at all`() {
        seeder(hash = PRECOMPUTED_HASH).seedIfConfigured()

        users.findLocalCredential(ADMIN_EMAIL).shouldNotBeNull().passwordHash shouldBe PRECOMPUTED_HASH
        hasher.hashCalls shouldBe 0
        users
            .findByEmail(ADMIN_EMAIL)
            .shouldNotBeNull()
            .mustChangePassword
            .shouldBeTrue()
    }

    @Test
    fun `a restart never resets a changed password - seeding is create-if-absent`() {
        val seed = seeder(plaintext = SEED_PASSWORD)
        seed.seedIfConfigured()
        val userId = users.findByEmail(ADMIN_EMAIL).shouldNotBeNull().id
        // The admin changed the seeded password at first login (§5A.4 cleared the flag).
        users.setPassword(userId, "hash:a-brand-new-password", mustChange = false)

        seed.seedIfConfigured()

        users.findLocalCredential(ADMIN_EMAIL).shouldNotBeNull().passwordHash shouldBe "hash:a-brand-new-password"
        hasher.hashCalls shouldBe 1 // only the original seed
        auditEvents("auth.password.seeded") shouldBe 1
    }

    @Test
    fun `a deployment still running the one-time credential is visible to the operator`() {
        val seed = seeder(plaintext = SEED_PASSWORD)
        seed.seedIfConfigured()

        val lines = capturingLogs { seed.seedIfConfigured() }

        lines.any { it.contains("event=auth.local.one_time_credential_pending") } shouldBe true
    }

    @Test
    fun `seeding without a bootstrap admin email refuses, naming the key`() {
        shouldThrow<IllegalStateException> {
            seeder(plaintext = SEED_PASSWORD, adminEmail = null).seedIfConfigured()
        }.message shouldBe "datapipelines.auth.bootstrap-admin-email is required to seed the local admin credential (§5A.2)"
    }

    @Test
    fun `no line the seed path logs contains the plaintext seed password`() {
        val lines =
            capturingLogs {
                seeder(plaintext = SEED_PASSWORD).seedIfConfigured()
                seeder(plaintext = SEED_PASSWORD).seedIfConfigured()
            }

        // Positive control (the 021 pattern): the expected event lines must be there,
        // or the negative below passes vacuously on an empty capture.
        lines.any { it.contains("event=auth.local.seeded") } shouldBe true
        lines.any { it.contains("event=auth.local.one_time_credential_pending") } shouldBe true
        lines.none { it.contains(SEED_PASSWORD) } shouldBe true
    }

    /**
     * 075 §G — the owner's stack, reproduced. Seed under address A; change the variable to B
     * and restart. The seed is idempotent by design (it fires only when the configured email
     * has no row), so B would otherwise be created as a SECOND admin while the login that
     * works stays A — and `app.sh` printed A's file value at a stack whose database held B.
     *
     * The contract: one WARN naming BOTH addresses, and NOTHING written.
     */
    @Test
    fun `a changed bootstrap-admin-email after seeding WARNs about the mismatch and writes nothing`() {
        seeder(plaintext = SEED_PASSWORD).seedIfConfigured()
        val seededId = users.findByEmail(ADMIN_EMAIL).shouldNotBeNull().id

        val other = "someone.else@datapipelines.test"
        val lines = capturingLogs { seeder(plaintext = SEED_PASSWORD, adminEmail = other).seedIfConfigured() }

        val mismatch = lines.single { it.contains("event=auth.local.bootstrap_mismatch") }
        mismatch.contains("configured=$other") shouldBe true
        mismatch.contains("seeded=$ADMIN_EMAIL") shouldBe true

        // Nothing written: no second admin, and the seeded account is untouched.
        users.findByEmail(other).shouldBeNull()
        users.findByEmail(ADMIN_EMAIL).shouldNotBeNull().id shouldBe seededId
        auditEvents("auth.password.seeded") shouldBe 1
    }

    /**
     * The falsification of the test above: when the configured address IS the seeded one,
     * no mismatch line exists. Without this, a seeder that logged the mismatch on every boot
     * would pass the test above and be useless.
     */
    @Test
    fun `no mismatch line when the configured address is the seeded one`() {
        seeder(plaintext = SEED_PASSWORD).seedIfConfigured()

        val lines = capturingLogs { seeder(plaintext = SEED_PASSWORD).seedIfConfigured() }

        lines.none { it.contains("event=auth.local.bootstrap_mismatch") } shouldBe true
        lines.any { it.contains("event=auth.local.one_time_credential_pending") } shouldBe true
    }

    private fun capturingLogs(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(LocalAdminSeeder::class.java) as ch.qos.logback.classic.Logger
        return capturingLogEvents(logger, block = block).map { it.formattedMessage }
    }

    private fun auditEvents(event: String): Int =
        checkNotNull(
            jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE event = '$event'", emptyMap<String, Any>(), Int::class.java),
        ) { "COUNT(*) returned no row" }

    private fun dataSource(): DriverManagerDataSource = SharedPostgres.dataSource()

    /** Records hash calls so the hash-form seed can prove the server never hashes (or sees) anything. */
    private class RecordingHasher : SecretHasher {
        var hashCalls = 0

        override fun hash(raw: String): String {
            hashCalls++
            return "hash:$raw"
        }

        override fun verify(
            encodedHash: String,
            raw: String,
        ): Boolean = encodedHash == "hash:$raw"
    }

    private companion object {
        const val ADMIN_EMAIL = "admin@datapipelines.test"
        const val SEED_PASSWORD = "one-time-seed-password-123"
        const val PRECOMPUTED_HASH = "\$argon2id\$v=19\$m=19456,t=2,p=1\$c2VlZA\$precomputed"
    }
}
