package co.datapipelines.web.admin

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.MfaAuditEvents
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.MfaSealer
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.MfaTokens
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.User
import co.datapipelines.auth.UserRepository
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.KeyProviderConfig
import co.datapipelines.datasources.crypto.KeyProviders
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.boot.Banner
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.core.env.MapPropertySource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.PrintStream
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.system.exitProcess

/**
 * Host operator CLI (`dp-admin`) for management MFA bootstrap, last-admin recovery, and bounded
 * seed rewrap (#1237, dp-auth-spec §§4, 8).
 *
 * Boots a minimal non-web Spring context with JDBC + Jackson only — no web listener, no Flyway,
 * no schedulers, no seeders, and no Redis — using the deployment's existing restricted runtime
 * database credentials. All framework output and diagnostics are routed strictly to `stderr`;
 * `stdout` carries ONLY the single one-time authorization token (or rewrap summary) on exit 0
 * and zero bytes on any non-zero exit.
 */
object DpAdminMain {
    private const val EXIT_OK = 0
    private const val EXIT_ERROR = 1
    private const val EXIT_USAGE = 2
    private const val BOOTSTRAP_ADMIN_EMAIL_PROPERTY = "datapipelines.auth.bootstrap-admin-email"

    @JvmStatic
    fun main(args: Array<String>) {
        val realOut = System.out
        System.setOut(System.err)
        val code = execute(args, realOut, System.err)
        exitProcess(code)
    }

    /**
     * Parses [args], runs the requested host operator action against a minimal non-web context,
     * writes the machine output to [out] and diagnostics to [err], and returns the process exit code.
     */
    fun execute(
        args: Array<String>,
        out: PrintStream,
        err: PrintStream,
        propertyOverrides: Map<String, Any> = emptyMap(),
        clock: () -> Instant = Instant::now,
    ): Int {
        val command =
            parseCommand(args) ?: run {
                printUsage(err)
                return EXIT_USAGE
            }
        return runWithContext(propertyOverrides, err) { ctx ->
            when (command) {
                is Command.BootstrapByMember -> runBootstrapByMember(ctx, command.memberId, out, err, clock)
                Command.BootstrapAdmin -> runBootstrapAdmin(ctx, out, err, clock)
                is Command.Rewrap -> runRewrap(ctx, command.batchSize, out, err, clock)
            }
        }
    }

    private sealed interface Command {
        data class BootstrapByMember(
            val memberId: UUID,
        ) : Command

        data object BootstrapAdmin : Command

        data class Rewrap(
            val batchSize: Int,
        ) : Command
    }

    @Suppress("ReturnCount")
    private fun parseCommand(args: Array<String>): Command? {
        if (args.isEmpty()) return null
        return when (args[0]) {
            "mfa-bootstrap" -> parseBootstrap(args.drop(1))
            "mfa-rewrap" -> parseRewrap(args.drop(1))
            else -> null
        }
    }

    @Suppress("ReturnCount")
    private fun parseBootstrap(rest: List<String>): Command? {
        if (rest.size == 1 && rest[0] == "--bootstrap-admin") {
            return Command.BootstrapAdmin
        }
        if (rest.size == 2 && rest[0] == "--member") {
            val id = runCatching { UUID.fromString(rest[1]) }.getOrNull() ?: return null
            return Command.BootstrapByMember(id)
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun parseRewrap(rest: List<String>): Command? {
        if (rest.isEmpty()) return Command.Rewrap(MfaSealer.DEFAULT_REWRAP_BATCH)
        if (rest.size == 2 && rest[0] == "--batch-size") {
            val size = rest[1].toIntOrNull() ?: return null
            if (size !in 1..MfaSealer.MAX_REWRAP_BATCH) return null
            return Command.Rewrap(size)
        }
        return null
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runWithContext(
        propertyOverrides: Map<String, Any>,
        err: PrintStream,
        block: (ConfigurableApplicationContext) -> Int,
    ): Int {
        val defaults =
            mapOf<String, Any>(
                "spring.flyway.enabled" to "false",
                "spring.main.register-shutdown-hook" to "false",
            )
        return try {
            val builder =
                SpringApplicationBuilder(DpAdminContext::class.java)
                    .web(WebApplicationType.NONE)
                    .bannerMode(Banner.Mode.OFF)
                    .logStartupInfo(false)
                    .properties(defaults)
            if (propertyOverrides.isNotEmpty()) {
                builder.initializers(
                    ApplicationContextInitializer<ConfigurableApplicationContext> { ctx ->
                        ctx.environment.propertySources.addFirst(MapPropertySource("dp-admin-overrides", propertyOverrides))
                    },
                )
            }
            builder.run().use(block)
        } catch (e: Exception) {
            err.println("dp-admin: failed (${e.javaClass.simpleName}): ${e.message ?: "unexpected error"}")
            EXIT_ERROR
        }
    }

    private fun runBootstrapByMember(
        ctx: ConfigurableApplicationContext,
        memberId: UUID,
        out: PrintStream,
        err: PrintStream,
        clock: () -> Instant,
    ): Int {
        val jdbc = ctx.getBean(NamedParameterJdbcTemplate::class.java)
        val userRepo = UserRepository(jdbc)
        val mfaRepo = MfaRepository(jdbc)
        val user = userRepo.findById(memberId)
        if (user == null || !isEligibleBootstrapTarget(user, mfaRepo)) {
            err.println("dp-admin: member '$memberId' is missing, inactive, non-human, or not eligible for MFA bootstrap.")
            return EXIT_ERROR
        }
        return issueHostBootstrapToken(ctx, user, mfaRepo, out, err, clock)
    }

    private fun isEligibleBootstrapTarget(
        user: User,
        mfaRepo: MfaRepository,
    ): Boolean = user.isHuman && user.isActive && mfaRepo.isEligibleBootstrapMember(user.id)

    @Suppress("ReturnCount")
    private fun runBootstrapAdmin(
        ctx: ConfigurableApplicationContext,
        out: PrintStream,
        err: PrintStream,
        clock: () -> Instant,
    ): Int {
        val email =
            ctx.environment
                .getProperty(BOOTSTRAP_ADMIN_EMAIL_PROPERTY)
                ?.trim()
                ?.lowercase()
        if (email.isNullOrEmpty()) {
            err.println("dp-admin: $BOOTSTRAP_ADMIN_EMAIL_PROPERTY is not configured.")
            return EXIT_ERROR
        }
        val jdbc = ctx.getBean(NamedParameterJdbcTemplate::class.java)
        val matches = findHumanByEmail(jdbc, email)
        if (matches.size != 1) {
            val detail = if (matches.isEmpty()) "not found" else "ambiguous (${matches.size} rows)"
            err.println("dp-admin: configured bootstrap admin is $detail; refusing to create or guess a user.")
            return EXIT_ERROR
        }
        val admin = matches.single()
        if (!admin.isActive || !admin.isAdmin) {
            err.println("dp-admin: configured bootstrap admin '${admin.id}' must already be an active super admin.")
            return EXIT_ERROR
        }
        return issueHostBootstrapToken(ctx, admin, MfaRepository(jdbc), out, err, clock)
    }

    private fun issueHostBootstrapToken(
        ctx: ConfigurableApplicationContext,
        member: User,
        mfaRepo: MfaRepository,
        out: PrintStream,
        err: PrintStream,
        clock: () -> Instant,
    ): Int {
        val dataSource = ctx.getBean(DataSource::class.java)
        val jdbc = ctx.getBean(NamedParameterJdbcTemplate::class.java)
        val objectMapper = ctx.getBean(ObjectMapper::class.java)
        val auditLogger = AuditLogger(jdbc, objectMapper)
        val tx = TransactionTemplate(DataSourceTransactionManager(dataSource))
        val now = clock()
        val rawToken = MfaTokens.generateOpaqueToken()
        val digest = MfaTokens.sha256Hex(rawToken)
        val expiresAt = now.plusSeconds(MfaTokens.ENROLLMENT_AUTH_TTL_SECONDS)
        val newEpoch =
            tx.execute {
                val epoch = mfaRepo.resetAuthenticator(member.id, now)
                mfaRepo.invalidateOpenChallenges(member.id, now)
                mfaRepo.revokeOpenEnrollmentAuthorizations(member.id, now)
                mfaRepo.insertEnrollmentAuthorization(
                    id = UUID.randomUUID(),
                    tokenDigest = digest,
                    memberId = member.id,
                    issuedBy = null,
                    issuedVia = MfaService.ISSUED_VIA_HOST_BOOTSTRAP,
                    createdAt = now,
                    expiresAt = expiresAt,
                )
                auditLogger.log(
                    event = MfaAuditEvents.FACTOR_RESET,
                    userId = member.id,
                    details =
                        mapOf(
                            "actor" to MfaService.ISSUED_VIA_HOST_BOOTSTRAP,
                            "via" to MfaService.ISSUED_VIA_HOST_BOOTSTRAP,
                            "epoch" to epoch,
                        ),
                )
                epoch
            } ?: error("Bootstrap transaction returned no epoch")
        err.println("dp-admin: issued 15-minute enrollment token for member=${member.id} epoch=$newEpoch expires_at=$expiresAt")
        out.println(rawToken)
        return EXIT_OK
    }

    private fun runRewrap(
        ctx: ConfigurableApplicationContext,
        batchSize: Int,
        out: PrintStream,
        err: PrintStream,
        clock: () -> Instant,
    ): Int {
        val dataSource = ctx.getBean(DataSource::class.java)
        val jdbc = ctx.getBean(NamedParameterJdbcTemplate::class.java)
        val env = ctx.environment
        val encryptor =
            CredentialEncryptor(
                KeyProviders.create(env.getProperty(KeyProviders.PROPERTY), EnvKeyProviderConfig(env)),
            )
        val sealer =
            MfaSealer(
                object : SecretSealer {
                    override fun seal(
                        plaintext: String,
                        aad: String,
                    ): ByteArray = encryptor.encrypt(plaintext, aad)

                    override fun open(
                        sealed: ByteArray,
                        aad: String,
                    ): String = encryptor.decrypt(sealed, aad)

                    override fun currentKeyVersion(): Int = encryptor.currentKeyVersion
                },
            )
        val tx = TransactionTemplate(DataSourceTransactionManager(dataSource))
        val summary = sealer.rewrapBatch(MfaRepository(jdbc), tx, batchSize, clock)
        err.println("dp-admin: rewrap batch completed")
        out.println(
            "rewrapped=${summary.rewrapped} remaining=${summary.remaining} current_key_version=${summary.currentKeyVersion}",
        )
        return EXIT_OK
    }

    private fun findHumanByEmail(
        jdbc: NamedParameterJdbcTemplate,
        normalizedEmail: String,
    ): List<User> {
        val userRepo = UserRepository(jdbc)
        val ids =
            jdbc.query(
                "SELECT id FROM public.users WHERE LOWER(email) = :email AND kind = 'human'",
                mapOf("email" to normalizedEmail),
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }
        return ids.mapNotNull(userRepo::findById)
    }

    private fun printUsage(err: PrintStream) {
        err.println("Usage:")
        err.println("  dp-admin mfa-bootstrap --member <uuid>")
        err.println("  dp-admin mfa-bootstrap --bootstrap-admin")
        err.println("  dp-admin mfa-rewrap [--batch-size <1..1000>]")
    }

    private class EnvKeyProviderConfig(
        private val environment: Environment,
    ) : KeyProviderConfig {
        override fun string(key: String): String? = environment.getProperty(key)

        override fun map(key: String): Map<String, String> =
            Binder
                .get(environment)
                .bind(key, Bindable.mapOf(String::class.java, String::class.java))
                .orElse(emptyMap())
    }

    @Configuration
    @Import(
        DataSourceAutoConfiguration::class,
        JdbcTemplateAutoConfiguration::class,
        JacksonAutoConfiguration::class,
    )
    class DpAdminContext
}
