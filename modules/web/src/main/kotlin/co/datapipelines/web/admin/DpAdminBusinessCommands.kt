package co.datapipelines.web.admin

import co.datapipelines.application.business.BusinessOperatorFacade
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProperties
import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.auth.business.BusinessSetupService
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.sql.DataSource

/**
 * Isolated Business bootstrap, recovery, and confirmation subcommands for [DpAdminMain] (#1292 §A.3.4).
 *
 * Strictly gated on `datapipelines.business.enabled=true`. Never accepts one-time proof tokens in argv;
 * `business-confirm` reads the proof token from protected stdin only and never echoes it.
 */
internal object DpAdminBusinessCommands {
    private const val MAX_STDIN_PROOF_CHARS = 256
    private const val EXIT_OK = 0
    private const val EXIT_ERROR = 1
    private const val EXIT_USAGE = 2

    sealed interface BusinessCommand {
        data class Bootstrap(
            val targetPrincipalId: UUID,
            val operatorId: String,
            val evidenceRef: String,
            val reasonCode: String,
            val expectedRevision: Long,
        ) : BusinessCommand

        data class Recover(
            val targetPrincipalId: UUID,
            val operatorId: String,
            val reviewerId: String,
            val evidenceRef: String,
            val reasonCode: String,
            val expectedRevision: Long,
        ) : BusinessCommand

        data class Confirm(
            val targetPrincipalId: UUID,
            val expectedRevision: Long,
        ) : BusinessCommand
    }

    data class BusinessOutcome(
        val exitCode: Int,
        val stdoutLine: String? = null,
    ) {
        override fun toString(): String =
            "BusinessOutcome(exitCode=$exitCode, stdoutLine=${if (stdoutLine == null) "none" else "[REDACTED]"})"
    }

    fun parse(
        subcommand: String,
        rest: List<String>,
    ): BusinessCommand? {
        val flags = parseFlags(rest) ?: return null
        if ("--proof" in flags || "--token" in flags) return null
        return when (subcommand) {
            "business-bootstrap" -> parseBootstrap(flags)
            "business-recover" -> parseRecover(flags)
            "business-confirm" -> parseConfirm(flags)
            else -> null
        }
    }

    fun run(
        ctx: ConfigurableApplicationContext,
        command: BusinessCommand,
        stdin: InputStream,
        err: PrintStream,
    ): BusinessOutcome {
        val enabled =
            ctx.environment
                .getProperty(BusinessProperties.ENABLED_KEY)
                ?.trim()
                ?.equals("true", ignoreCase = true) == true
        if (!enabled) {
            err.println("dp-admin: Business metadata is disabled (${BusinessProperties.ENABLED_KEY} must be true).")
            return BusinessOutcome(EXIT_ERROR)
        }
        val dataSource = ctx.getBean(DataSource::class.java)
        val jdbc = JdbcTemplate(dataSource)
        val installationRepo = BusinessInstallationRepository(jdbc)
        val identityRepo = BusinessIdentityRepository(jdbc)
        val customRoleRepo = BusinessCustomRoleRepository(jdbc)
        val grantRepo = BusinessGrantRepository(jdbc, installationRepo, identityRepo, customRoleRepo)
        val facade = BusinessOperatorFacade(BusinessSetupService(installationRepo, identityRepo, grantRepo), installationRepo)
        val tx = TransactionTemplate(DataSourceTransactionManager(dataSource))
        return executeCommand(facade, tx, command, stdin, err)
    }

    fun printUsageLines(err: PrintStream) {
        err.println(
            "  dp-admin business-bootstrap --target <uuid> --operator <id> --evidence <ref> " +
                "--reason <code> --revision <positive-int>",
        )
        err.println(
            "  dp-admin business-recover --target <uuid> --operator <id> --reviewer <id> --evidence <ref> " +
                "--reason <code> --revision <positive-int>",
        )
        err.println(
            "  dp-admin business-confirm --target <uuid> --revision <positive-int>  (proof on stdin)",
        )
    }

    private fun executeCommand(
        facade: BusinessOperatorFacade,
        tx: TransactionTemplate,
        command: BusinessCommand,
        stdin: InputStream,
        err: PrintStream,
    ): BusinessOutcome =
        try {
            when (command) {
                is BusinessCommand.Bootstrap -> runBootstrap(facade, tx, command, err)
                is BusinessCommand.Recover -> runRecover(facade, tx, command, err)
                is BusinessCommand.Confirm -> runConfirm(facade, tx, command, stdin, err)
            }
        } catch (ex: BusinessSetupException) {
            err.println("dp-admin: business setup refused (${ex.code}): ${ex.message}")
            BusinessOutcome(EXIT_ERROR)
        }

    private fun runBootstrap(
        facade: BusinessOperatorFacade,
        tx: TransactionTemplate,
        cmd: BusinessCommand.Bootstrap,
        err: PrintStream,
    ): BusinessOutcome {
        val result =
            requireNotNull(
                tx.execute {
                    facade.issueBootstrapProof(
                        BusinessSetupIssueRequest(
                            targetPrincipalId = cmd.targetPrincipalId,
                            operatorId = cmd.operatorId,
                            reviewerId = null,
                            evidenceRef = cmd.evidenceRef,
                            reasonCode = cmd.reasonCode,
                            expectedRevision = cmd.expectedRevision,
                        ),
                    )
                },
            )
        err.println(
            "dp-admin: issued 10-minute Business bootstrap proof id=${result.proofId} " +
                "target=${result.targetPrincipalId} revision=${result.expectedRevision} expires_at=${result.expiresAt}",
        )
        return BusinessOutcome(EXIT_OK, result.proofToken)
    }

    private fun runRecover(
        facade: BusinessOperatorFacade,
        tx: TransactionTemplate,
        cmd: BusinessCommand.Recover,
        err: PrintStream,
    ): BusinessOutcome {
        val result =
            requireNotNull(
                tx.execute {
                    facade.issueRecoveryProof(
                        BusinessSetupIssueRequest(
                            targetPrincipalId = cmd.targetPrincipalId,
                            operatorId = cmd.operatorId,
                            reviewerId = cmd.reviewerId,
                            evidenceRef = cmd.evidenceRef,
                            reasonCode = cmd.reasonCode,
                            expectedRevision = cmd.expectedRevision,
                        ),
                    )
                },
            )
        err.println(
            "dp-admin: issued 10-minute Business recovery proof id=${result.proofId} " +
                "target=${result.targetPrincipalId} revision=${result.expectedRevision} expires_at=${result.expiresAt}",
        )
        return BusinessOutcome(EXIT_OK, result.proofToken)
    }

    private fun runConfirm(
        facade: BusinessOperatorFacade,
        tx: TransactionTemplate,
        cmd: BusinessCommand.Confirm,
        stdin: InputStream,
        err: PrintStream,
    ): BusinessOutcome {
        val token = readProofFromStdin(stdin)
        if (token == null) {
            err.println("dp-admin: business-confirm requires a non-empty one-time proof token on stdin (never on argv).")
            return BusinessOutcome(EXIT_USAGE)
        }
        val result =
            requireNotNull(
                tx.execute {
                    facade.confirmProof(
                        BusinessSetupConfirmRequest(
                            proofToken = token,
                            targetPrincipalId = cmd.targetPrincipalId,
                            expectedRevision = cmd.expectedRevision,
                        ),
                    )
                },
            )
        err.println(
            "dp-admin: confirmed Business ${result.purpose} for principal=${result.principalId} " +
                "assignment=${result.assignmentId} revision=${result.resultingRevision}",
        )
        return BusinessOutcome(EXIT_OK, "OK")
    }

    private fun readProofFromStdin(stdin: InputStream): String? {
        val reader = BufferedReader(InputStreamReader(stdin, StandardCharsets.UTF_8))
        val line = reader.readLine()?.trim() ?: return null
        return line.takeIf { it.isNotEmpty() && it.length <= MAX_STDIN_PROOF_CHARS }
    }

    private fun parseFlags(rest: List<String>): Map<String, String>? {
        if (rest.isEmpty() || rest.size % 2 != 0) return null
        val map = linkedMapOf<String, String>()
        var i = 0
        while (i < rest.size) {
            val key = rest[i]
            val value = rest[i + 1]
            if (!key.startsWith("--") || key in map || value.isBlank()) return null
            map[key] = value.trim()
            i += 2
        }
        return map
    }

    private fun parseBootstrap(flags: Map<String, String>): BusinessCommand.Bootstrap? {
        val allowed = setOf("--target", "--operator", "--evidence", "--reason", "--revision")
        if (flags.keys != allowed) return null
        val target = parseUuid(flags.getValue("--target")) ?: return null
        val revision = parsePositiveLong(flags.getValue("--revision")) ?: return null
        return BusinessCommand.Bootstrap(
            targetPrincipalId = target,
            operatorId = flags.getValue("--operator"),
            evidenceRef = flags.getValue("--evidence"),
            reasonCode = flags.getValue("--reason"),
            expectedRevision = revision,
        )
    }

    private fun parseRecover(flags: Map<String, String>): BusinessCommand.Recover? {
        val allowed = setOf("--target", "--operator", "--reviewer", "--evidence", "--reason", "--revision")
        if (flags.keys != allowed) return null
        val target = parseUuid(flags.getValue("--target")) ?: return null
        val revision = parsePositiveLong(flags.getValue("--revision")) ?: return null
        return BusinessCommand.Recover(
            targetPrincipalId = target,
            operatorId = flags.getValue("--operator"),
            reviewerId = flags.getValue("--reviewer"),
            evidenceRef = flags.getValue("--evidence"),
            reasonCode = flags.getValue("--reason"),
            expectedRevision = revision,
        )
    }

    private fun parseConfirm(flags: Map<String, String>): BusinessCommand.Confirm? {
        val allowed = setOf("--target", "--revision")
        if (flags.keys != allowed) return null
        val target = parseUuid(flags.getValue("--target")) ?: return null
        val revision = parsePositiveLong(flags.getValue("--revision")) ?: return null
        return BusinessCommand.Confirm(targetPrincipalId = target, expectedRevision = revision)
    }

    private fun parseUuid(raw: String): UUID? = runCatching { UUID.fromString(raw) }.getOrNull()

    private fun parsePositiveLong(raw: String): Long? = raw.toLongOrNull()?.takeIf { it >= 1L }
}
