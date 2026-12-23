package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.DriverManager
import java.util.UUID

/**
 * The documented removal of an additional key version, proved with the SHIPPED `env` provider
 * (#1237 r8 Part B, D7/D8): `dp-admin mfa-rewrap` built through `KeyProviders.create` as the command
 * builds it, and a sign-in through an application started on the documented final configuration —
 * version 1 kept (`datapipelines.db.encryption-key`, required at every start), version 3 current,
 * version 2 gone ([Datasources §7.3](docs/datasources.md)).
 *
 * One dedicated application on its own database: the command walks every authenticator of the
 * database it is given, and the existing two-replica suite's database holds the super admin's
 * placeholder seed, which no key opens, so the command's exact stdout cannot be asserted there.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
class MfaKeyRemovalE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Test
    fun `an additional key version is removed after a clean rewrap and the shipped provider signs members in on the final keys`() {
        val (rewrappedMember, rewrappedSecret) = memberSealedOnVersionTwo("removal-rewrapped")

        val rewrap = DpAdminCli.run(arrayOf("mfa-rewrap", "--batch-size", "10"), db, keys(K1, 2 to K2, 3 to K3))
        rewrap.exitCode shouldBe 0
        rewrap.stdout shouldBe "rewrapped=1 remaining=0 pending=0 current_key_version=3\n"
        keyVersionOf(rewrappedMember) shouldBe 3

        // The final configuration, version 2 gone: the shipped provider starts and finds nothing left.
        val final = DpAdminCli.run(arrayOf("mfa-rewrap", "--batch-size", "10"), db, keys(K1, 3 to K3))
        final.exitCode shouldBe 0
        final.stdout shouldBe "rewrapped=0 remaining=0 pending=0 current_key_version=3\n"

        val signedIn = signIn(rewrappedMember.email, rewrappedSecret)
        signedIn.statusCode shouldBe 302
        signedIn.header("Location") shouldBe "/dashboard"
        (signedIn.cookie("dp_session") != null) shouldBe true

        // Control: sealed on version 2 AFTER the runs, so nothing rewrapped it. The application on the
        // final keys cannot open it, so the case can fail.
        val (controlMember, controlSecret) = memberSealedOnVersionTwo("removal-control")
        val control = signIn(controlMember.email, controlSecret)
        println("r8-control sign-in status=${control.statusCode} location=${control.header("Location")}")
        withClue("the control's sign-in must not issue a session") { (control.cookie("dp_session") == null) shouldBe true }
        val controlRun = DpAdminCli.run(arrayOf("mfa-rewrap", "--batch-size", "10"), db, keys(K1, 3 to K3))
        println("r8-control rewrap exit=${controlRun.exitCode} stdout=${controlRun.stdout.trim()} stderr=${controlRun.stderr.trim()}")
        controlRun.exitCode shouldBe 1
    }

    private data class Member(
        val id: UUID,
        val email: String,
    )

    /** A local member whose ACTIVE authenticator is sealed on version 2 with [K2]; returns the member and the seed. */
    private fun memberSealedOnVersionTwo(prefix: String): Pair<Member, String> {
        val email = "$prefix-${UUID.randomUUID().toString().take(8)}@removal.test"
        val id = UUID.randomUUID()
        val hash = E2eAuth.argon2Hash(PASSWORD)
        sql(
            SharedE2e.withHumanDirectory(
                "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, password_hash) " +
                    "VALUES ('$id', '$email', 'Removal Member', 'local', '$email', TRUE, FALSE, '$hash')",
            ),
        )
        val secret = E2eMfa.generateBase32Secret()
        val sealed = E2eMfa.sealSeed(K2, id, secret, keyVersion = 2)
        E2eSession.seedAuthenticator(db.jdbcUrl, db.username, db.password, id.toString(), secretSealed = sealed, keyVersion = 2)
        keyVersionOf(Member(id, email)) shouldBe 2
        return Member(id, email) to secret
    }

    /** Password, then the authenticator's current code, over HTTP on the running application. */
    private fun signIn(
        email: String,
        secret: String,
    ): Response {
        val page = given().port(port).get("/login")
        page.statusCode shouldBe 200
        val csrf = Regex("""name="_csrf" value="([^"]+)"""").find(page.asString())?.groupValues?.get(1) ?: error("no _csrf on /login")
        val cookies =
            page
                .detailedCookies()
                .asList()
                .associate { it.name to it.value }
                .toMutableMap()
        val login =
            given()
                .port(port)
                .cookies(cookies)
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("email", email)
                .formParam("password", PASSWORD)
                .redirects()
                .follow(false)
                .post("/login")
        login.header("Location") shouldBe "/auth/mfa/challenge"
        cookies += login.detailedCookies().asList().associate { it.name to it.value }
        val formCsrf = cookies["dp_csrf"] ?: csrf
        return given()
            .port(port)
            .cookies(cookies)
            .header("Origin", "http://localhost:$port")
            .header("Sec-Fetch-Site", "same-origin")
            .contentType(ContentType.URLENC)
            .formParam("_csrf", formCsrf)
            .formParam("code", E2eMfa.totpCode(secret, E2eMfa.currentStep()))
            .redirects()
            .follow(false)
            .post("/auth/mfa/challenge")
    }

    private fun keyVersionOf(member: Member): Int = keyVersionOf(member.id)

    private fun keyVersionOf(memberId: UUID): Int =
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT encryption_key_version FROM public.member_authenticators WHERE member_id = '$memberId'").use {
                    check(it.next()) { "no authenticator for $memberId" }
                    it.getInt(1)
                }
            }
        }

    private fun sql(statement: String) {
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { c -> c.createStatement().use { it.execute(statement) } }
    }

    /** The `env` provider's settings: version 1 and the additional versions, the highest current. */
    private fun keys(
        versionOne: String,
        vararg additional: Pair<Int, String>,
    ): Map<String, Any> =
        buildMap {
            put("datapipelines.db.encryption-key", versionOne)
            additional.forEach { (version, key) -> put("datapipelines.db.encryption-keys.$version", key) }
            put("datapipelines.db.encryption-key-current", additional.maxOf { it.first }.toString())
        }

    companion object {
        private const val PASSWORD = "Removal-Strong-Password-1237!"
        private val K1 = E2eSession.newSecret()
        private val K2 = E2eSession.newSecret()
        private val K3 = E2eSession.newSecret()
        private val JWT_SECRET = E2eSession.newSecret()
        private val db: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("mfa_key_removal_1237") }

        /** The documented final configuration: version 1 kept, version 3 current, version 2 absent. */
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { db.jdbcUrl }
            registry.add("spring.datasource.username") { db.username }
            registry.add("spring.datasource.password") { db.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { K1 }
            registry.add("datapipelines.db.encryption-keys.3") { K3 }
            registry.add("datapipelines.db.encryption-key-current") { "3" }
            registry.add("datapipelines.auth.local.enabled") { true }
            registry.add("datapipelines.auth.oauth.enabled") { false }
            registry.add("datapipelines.auth.rate-limit.login-per-minute") { 100 }
        }
    }
}
