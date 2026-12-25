package co.datapipelines.web.admin

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.MfaFactorReset
import co.datapipelines.auth.MfaFactorResetHook
import co.datapipelines.auth.MfaFactorResetHooksConfiguration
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
import co.datapipelines.persistence.FailureShape
import co.datapipelines.web.configuration.ConfigurationCatalogConfiguration
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.boot.Banner
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.core.env.MapPropertySource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.sql.SQLException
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
 * database credentials. All framework output and diagnostics go to `stderr`. On exit 0,
 * `stdout` carries the single one-time authorization token, the rewrap summary, or the one JSON
 * object of `config-export`, `config-reset` and `config-rotate-generation` (#1362). A nonzero
 * exit means nothing usable was delivered, and callers discard anything on `stdout`. The one
 * exception is `config-preflight` (#1361): its report is one JSON line on exit 0 and also on exit 1
 * when the report itself names a refusal. Its other failures leave `stdout` empty.
 *
 * Order of a run (#1237 r2 C3): the action computes its exit code and its one stdout line without
 * writing it; the context is closed in its own `try` (a close failure is one stderr diagnostic and
 * never changes the exit code); only then, and only for exit 0 or a preflight report, the line is
 * written to stdout, flushed and checked with `checkError()`. A failed write is a stderr diagnostic
 * and exit 1. So for every other command a nonzero exit means no usable output was delivered:
 * anything that reached stdout is discarded and the operator runs the command again (a second
 * bootstrap revokes the first authorization, and a reset or rotation with the same operation ID
 * returns the receipt of the one that was committed).
 */
object DpAdminMain {
    private const val EXIT_OK = 0
    private const val EXIT_ERROR = 1
    private const val EXIT_USAGE = 2
    private const val MAX_CAUSE_DEPTH = 16
    private const val BOOTSTRAP_ADMIN_EMAIL_PROPERTY = "datapipelines.auth.bootstrap-admin-email"
    private const val RESET_UNREADABLE =
        "dp-admin: config-reset could not read its proposal from stdin; nothing was submitted. Run the command again."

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
     * [closeContext] is a test seam: it closes the context after the action (the framework swallows
     * bean-destroy errors, so a close failure cannot be produced with a throwing bean).
     */
    fun execute(
        args: Array<String>,
        out: PrintStream,
        err: PrintStream,
        propertyOverrides: Map<String, Any> = emptyMap(),
        clock: () -> Instant = Instant::now,
        closeContext: (ConfigurableApplicationContext) -> Unit = { it.close() },
        stdin: InputStream = System.`in`,
    ): Int =
        executeWithSeams(
            args = args,
            out = out,
            err = err,
            propertyOverrides = propertyOverrides,
            clock = clock,
            closeContext = closeContext,
            extraInitializers = emptyList(),
            beforeIssue = {},
            stdin = stdin,
        )

    /**
     * Test seam exposing context initializers (to register a recording/throwing
     * [MfaFactorResetHook] bean in [DpAdminContext]) and a [beforeIssue] hook invoked after target
     * selection and before the issuing transaction (#1237 r9 C10).
     */
    @Suppress("LongParameterList")
    fun executeWithSeams(
        args: Array<String>,
        out: PrintStream,
        err: PrintStream,
        propertyOverrides: Map<String, Any> = emptyMap(),
        clock: () -> Instant = Instant::now,
        closeContext: (ConfigurableApplicationContext) -> Unit = { it.close() },
        extraInitializers: List<ApplicationContextInitializer<ConfigurableApplicationContext>> = emptyList(),
        beforeIssue: () -> Unit = {},
        stdin: InputStream = System.`in`,
    ): Int {
        // Only config-reset reads its document while the command is parsed, before any context exists: a failed read submits nothing.
        val command =
            try {
                parseCommand(args, stdin)
            } catch (
                _: IOException,
            ) {
                err.println(RESET_UNREADABLE)
                return EXIT_ERROR
            }
        if (command == null) {
            printUsage(err)
            return EXIT_USAGE
        }
        val outcome =
            runWithContext(propertyOverrides, err, closeContext, extraInitializers) { ctx ->
                when (command) {
                    is Command.BootstrapByMember -> {
                        runBootstrapByMember(ctx, command.memberId, err, clock, beforeIssue)
                    }

                    Command.BootstrapAdmin -> {
                        runBootstrapAdmin(ctx, err, clock, beforeIssue)
                    }

                    is Command.Rewrap -> {
                        runRewrap(ctx, command.batchSize, err, clock)
                    }

                    is Command.Business -> {
                        val res = DpAdminBusinessCommands.run(ctx, command.business, stdin, err)
                        Outcome(res.exitCode, res.stdoutLine)
                    }

                    Command.ConfigurationPreflight -> {
                        val report = DpAdminConfigurationPreflight.run(ctx)
                        Outcome(if (report.errors.isEmpty()) EXIT_OK else EXIT_ERROR, report.json(), reportsRefusal = true)
                    }

                    is Command.Configuration -> {
                        DpAdminConfigurationCommands.run(ctx, command.host, err)?.let { Outcome(EXIT_OK, it) } ?: FAILED
                    }
                }
            }
        return deliver(outcome, out, err)
    }

    /**
     * An action's exit code and the one stdout line it would deliver on exit 0 (never written by the action). With
     * [reportsRefusal] the line is a report that is delivered on a refusal too.
     */
    private data class Outcome(
        val exitCode: Int,
        val stdoutLine: String? = null,
        val reportsRefusal: Boolean = false,
    ) {
        override fun toString(): String = "Outcome(exitCode=$exitCode, stdoutLine=${if (stdoutLine == null) "none" else "[REDACTED]"})"
    }

    private val FAILED = Outcome(EXIT_ERROR)

    /** The last step of a run: write the line for exit 0 or a preflight report only, flush, and prove it was delivered. */
    private fun deliver(
        outcome: Outcome,
        out: PrintStream,
        err: PrintStream,
    ): Int {
        val line = outcome.stdoutLine
        val delivers = outcome.exitCode == EXIT_OK || outcome.reportsRefusal
        if (!delivers || line == null) return outcome.exitCode
        out.println(line)
        out.flush()
        if (out.checkError()) {
            err.println("dp-admin: failed to write the result to stdout; nothing usable was delivered. Run the command again.")
            return EXIT_ERROR
        }
        return outcome.exitCode
    }

    private sealed interface Command {
        data class BootstrapByMember(
            val memberId: UUID,
        ) : Command

        data object BootstrapAdmin : Command

        data class Rewrap(
            val batchSize: Int,
        ) : Command

        data class Business(
            val business: DpAdminBusinessCommands.BusinessCommand,
        ) : Command

        data object ConfigurationPreflight : Command

        class Configuration(
            val host: DpAdminConfigurationCommands.HostRequest,
        ) : Command
    }

    @Suppress("ReturnCount")
    private fun parseCommand(
        args: Array<String>,
        stdin: InputStream,
    ): Command? {
        if (args.isEmpty()) return null
        return when (args[0]) {
            "mfa-bootstrap" -> {
                parseBootstrap(args.drop(1))
            }

            "mfa-rewrap" -> {
                parseRewrap(args.drop(1))
            }

            "business-bootstrap", "business-recover", "business-confirm" -> {
                DpAdminBusinessCommands.parse(args[0], args.drop(1))?.let(Command::Business)
            }

            "config-preflight" -> {
                Command.ConfigurationPreflight.takeIf { args.size == 1 }
            }

            "config-export", "config-reset", "config-rotate-generation" -> {
                DpAdminConfigurationCommands.parse(args[0], args.drop(1), stdin)?.let(Command::Configuration)
            }

            else -> {
                null
            }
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

    // A CLI's outermost boundary: any failure of startup or the action is one stderr line and
    // exit 1; any failure of the close is one stderr line and changes nothing (C3).
    @Suppress("TooGenericExceptionCaught")
    private fun runWithContext(
        propertyOverrides: Map<String, Any>,
        err: PrintStream,
        closeContext: (ConfigurableApplicationContext) -> Unit,
        extraInitializers: List<ApplicationContextInitializer<ConfigurableApplicationContext>>,
        block: (ConfigurableApplicationContext) -> Outcome,
    ): Outcome {
        val ctx =
            try {
                buildContext(propertyOverrides, extraInitializers).run()
            } catch (e: Exception) {
                reportFailure(err, e)
                return FAILED
            }
        val outcome =
            try {
                block(ctx)
            } catch (e: Exception) {
                reportFailure(err, e)
                FAILED
            }
        try {
            closeContext(ctx)
        } catch (e: Exception) {
            err.println("dp-admin: closing the context failed (${e.javaClass.simpleName}); the exit code and the result are unchanged.")
        }
        return outcome
    }

    private fun buildContext(
        propertyOverrides: Map<String, Any>,
        extraInitializers: List<ApplicationContextInitializer<ConfigurableApplicationContext>>,
    ): SpringApplicationBuilder {
        val defaults =
            mapOf<String, Any>(
                "spring.flyway.enabled" to "false",
                "spring.main.register-shutdown-hook" to "false",
            )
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
        extraInitializers.forEach { builder.initializers(it) }
        return builder
    }

    /**
     * Prints the exception message only after checking the entire cause chain for storage failures.
     * For a storage failure or an incomplete chain, prints the bounded class and SQLState form of
     * [FailureShape].
     */
    internal fun reportFailure(
        err: PrintStream,
        e: Throwable,
    ) {
        if (hasCompleteNonStorageCauseChain(e)) {
            err.println("dp-admin: failed (${FailureShape.cause(e)}): ${e.message ?: "unexpected error"}")
        } else {
            err.println("dp-admin: failed (${FailureShape.cause(e)}) sql_state=${FailureShape.sqlState(e)}")
        }
    }

    private fun hasCompleteNonStorageCauseChain(failure: Throwable): Boolean {
        var cause: Throwable? = failure
        repeat(MAX_CAUSE_DEPTH) {
            val current = cause ?: return true
            if (current is DataAccessException || current is TransactionException || current is SQLException) return false
            cause = current.cause
        }
        // A longer or cyclic chain cannot prove the message is safe to print.
        return cause == null
    }

    private fun runBootstrapByMember(
        ctx: ConfigurableApplicationContext,
        memberId: UUID,
        err: PrintStream,
        clock: () -> Instant,
        beforeIssue: () -> Unit,
    ): Outcome {
        val jdbc = ctx.getBean(NamedParameterJdbcTemplate::class.java)
        val userRepo = UserRepository(jdbc)
        val mfaRepo = MfaRepository(jdbc)
        val user = userRepo.findById(memberId)
        if (user == null || !isEligibleBootstrapTarget(user, mfaRepo)) {
            err.println("dp-admin: member '$memberId' is missing, inactive, non-human, or not eligible for MFA bootstrap.")
            return FAILED
        }
        beforeIssue()
        return issueHostBootstrapToken(
            ctx = ctx,
            memberId = user.id,
            userRepo = userRepo,
            mfaRepo = mfaRepo,
            err = err,
            clock = clock,
            revalidateTarget = { fresh -> fresh != null && isEligibleBootstrapTarget(fresh, mfaRepo) },
            refusalMessage = "dp-admin: member '$memberId' is no longer active or eligible for MFA bootstrap.",
        )
    }

    private fun isEligibleBootstrapTarget(
        user: User,
        mfaRepo: MfaRepository,
    ): Boolean = user.isHuman && user.isActive && mfaRepo.isEligibleBootstrapMember(user.id)

    @Suppress("ReturnCount")
    private fun runBootstrapAdmin(
        ctx: ConfigurableApplicationContext,
        err: PrintStream,
        clock: () -> Instant,
        beforeIssue: () -> Unit,
    ): Outcome {
        val email =
            ctx.environment
                .getProperty(BOOTSTRAP_ADMIN_EMAIL_PROPERTY)
                ?.trim()
                ?.lowercase()
        if (email.isNullOrEmpty()) {
            err.println("dp-admin: $BOOTSTRAP_ADMIN_EMAIL_PROPERTY is not configured.")
            return FAILED
        }
        val jdbc = ctx.getBean(NamedParameterJdbcTemplate::class.java)
        val matches = findHumanByEmail(jdbc, email)
        if (matches.size != 1) {
            val detail = if (matches.isEmpty()) "not found" else "ambiguous (${matches.size} rows)"
            err.println("dp-admin: configured bootstrap admin is $detail; refusing to create or guess a user.")
            return FAILED
        }
        val admin = matches.single()
        if (!admin.isActive || !admin.isAdmin) {
            err.println("dp-admin: configured bootstrap admin '${admin.id}' must already be an active super admin.")
            return FAILED
        }
        beforeIssue()
        return issueHostBootstrapToken(
            ctx = ctx,
            memberId = admin.id,
            userRepo = UserRepository(jdbc),
            mfaRepo = MfaRepository(jdbc),
            err = err,
            clock = clock,
            revalidateTarget = { fresh -> fresh != null && fresh.isHuman && fresh.isActive && fresh.isAdmin },
            refusalMessage = "dp-admin: configured bootstrap admin '${admin.id}' is no longer an active super admin.",
        )
    }

    @Suppress("LongParameterList")
    private fun issueHostBootstrapToken(
        ctx: ConfigurableApplicationContext,
        memberId: UUID,
        userRepo: UserRepository,
        mfaRepo: MfaRepository,
        err: PrintStream,
        clock: () -> Instant,
        revalidateTarget: (User?) -> Boolean,
        refusalMessage: String,
    ): Outcome {
        val dataSource = ctx.getBean(DataSource::class.java)
        val jdbc = ctx.getBean(NamedParameterJdbcTemplate::class.java)
        val objectMapper = ctx.getBean(ObjectMapper::class.java)
        val auditLogger = AuditLogger(jdbc, objectMapper)
        val resetHooks = ctx.getBeanProvider(MfaFactorResetHook::class.java).orderedStream().toList()
        val tx = TransactionTemplate(DataSourceTransactionManager(dataSource))
        val now = clock()
        val rawToken = MfaTokens.generateOpaqueToken()
        val digest = MfaTokens.sha256Hex(rawToken)
        val expiresAt = now.plusSeconds(MfaTokens.ENROLLMENT_AUTH_TTL_SECONDS)
        val newEpoch =
            tx.execute {
                val freshTarget = userRepo.findById(memberId)
                if (!revalidateTarget(freshTarget)) return@execute null
                MfaFactorReset.executeInTransaction(
                    repository = mfaRepo,
                    auditLogger = auditLogger,
                    resetHooks = resetHooks,
                    targetMemberId = memberId,
                    actorUserId = null,
                    issuedVia = MfaService.ISSUED_VIA_HOST_BOOTSTRAP,
                    tokenDigest = digest,
                    now = now,
                    expiresAt = expiresAt,
                )
            }
        if (newEpoch == null) {
            err.println(refusalMessage)
            return FAILED
        }
        err.println("dp-admin: issued 15-minute enrollment token for member=$memberId epoch=$newEpoch expires_at=$expiresAt")
        return Outcome(EXIT_OK, rawToken)
    }

    private fun runRewrap(
        ctx: ConfigurableApplicationContext,
        batchSize: Int,
        err: PrintStream,
        clock: () -> Instant,
    ): Outcome {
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
        val counts =
            "rewrapped=${summary.rewrapped} " +
                "remaining=${summary.remaining} pending=${summary.pendingSetups} " +
                "current_key_version=${summary.currentKeyVersion}"
        if (summary.failures.isNotEmpty()) {
            // C4: a failed row is named by member and failure class only — never a seed, ciphertext or key.
            summary.failures.forEach { err.println("dp-admin: rewrap failed member=${it.memberId} failure=${it.failureClass}") }
            err.println(
                "dp-admin: rewrap incomplete rewrapped=${summary.rewrapped} failed=${summary.failures.size} " +
                    "remaining=${summary.remaining} pending=${summary.pendingSetups} " +
                    "current_key_version=${summary.currentKeyVersion}",
            )
            return FAILED
        }
        err.println("dp-admin: rewrap batch completed")
        return Outcome(EXIT_OK, counts)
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
        DpAdminBusinessCommands.printUsageLines(err)
        err.println("  dp-admin config-preflight")
        DpAdminConfigurationCommands.printUsageLines(err)
    }

    private class EnvKeyProviderConfig(
        private val environment: Environment,
    ) : KeyProviderConfig {
        override fun string(key: String): String? = environment.getProperty(key)

        override fun map(key: String): Map<String, String> =
            Binder
                .get(environment)
                .bind(key, Bindable.mapOf(String::class.java, String::class.java))
                .orElseGet { emptyMap() }
    }

    /**
     * The non-web admin context. Boot 4 auto-configures Jackson 3, which provides no
     * `com.fasterxml.jackson.databind.ObjectMapper`; `issueHostBootstrapToken` obtains that bean for
     * `AuditLogger`, so the context imports Boot's Jackson 2 auto-configuration (deprecated in Boot 4,
     * named in full inside this suppressed declaration) until the Jackson 3 migration (#834).
     */
    @Suppress("DEPRECATION") // Boot 4 / Framework 7 deprecate the Jackson 2 types; kept until the Jackson 3 migration (#1378)
    @Configuration
    @Import(
        DataSourceAutoConfiguration::class,
        JdbcTemplateAutoConfiguration::class,
        org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration::class,
        MfaFactorResetHooksConfiguration::class,
        ConfigurationCatalogConfiguration::class,
    )
    class DpAdminContext
}
