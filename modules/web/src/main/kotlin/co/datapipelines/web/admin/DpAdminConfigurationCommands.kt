package co.datapipelines.web.admin

import co.datapipelines.application.configuration.ConfigurationAnswer
import co.datapipelines.application.configuration.ConfigurationCaller
import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationProposal
import co.datapipelines.application.configuration.ConfigurationRefusal
import co.datapipelines.application.configuration.ConfigurationRequest
import co.datapipelines.application.configuration.ConfigurationTag
import co.datapipelines.application.configuration.HostCommand
import co.datapipelines.application.configuration.HostText
import co.datapipelines.persistence.FailureShape
import co.datapipelines.web.configuration.ConfigurationCommandFactory
import com.fasterxml.jackson.core.json.JsonWriteFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import org.springframework.beans.factory.getBean
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.util.UUID
import javax.sql.DataSource

/** `dp-admin config-export`, `config-reset` and `config-rotate-generation` (#1362): inspection and offline recovery of the settings. */
internal object DpAdminConfigurationCommands {
    private const val OPERATOR = "--operator"
    private const val REASON = "--reason"
    private const val GENERATION = "--expected-generation"
    private const val REVISION = "--expected-revision"
    private const val OPERATION = "--operation-id"
    private const val BACKUP = "--backup-ref"
    private val mutationFlags = setOf(OPERATOR, REASON, GENERATION, REVISION, OPERATION)
    private val revisionForm = Regex("[1-9][0-9]{0,18}")

    /** ASCII only, so the terminal's or the container's charset cannot change a value. */
    private val output = JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build()

    sealed interface HostRequest {
        val name: String
        val caller: ConfigurationCaller.Host

        data object Export : HostRequest {
            override val name = "config-export"

            /** Export stores nothing, so this name appears nowhere. */
            override val caller = ConfigurationCaller.Host(name)
        }

        class Reset(
            override val caller: ConfigurationCaller.Host,
            val command: HostCommand,
            val proposal: ByteArray,
        ) : HostRequest {
            override val name = "config-reset"
        }

        class Rotate(
            override val caller: ConfigurationCaller.Host,
            val command: HostCommand,
            val backupReference: String,
        ) : HostRequest {
            override val name = "config-rotate-generation"
        }
    }

    /**
     * Null for anything that is a usage error. Reset reads its document from [stdin] once its flags are right, and a read
     * that fails throws to the caller. The other two take none, and refuse input that is already there without waiting for any.
     */
    fun parse(
        name: String,
        rest: List<String>,
        stdin: InputStream,
    ): HostRequest? =
        when (name) {
            "config-export" -> HostRequest.Export.takeIf { rest.isEmpty() && !hasInput(stdin) }
            "config-reset" -> parseReset(rest, stdin)
            "config-rotate-generation" -> parseRotate(rest)?.takeUnless { hasInput(stdin) }
            else -> null
        }

    /** The one line for stdout, or null after a refusal, which goes to [err] with its closed reason and nothing the caller typed. */
    fun run(
        ctx: ConfigurableApplicationContext,
        host: HostRequest,
        err: PrintStream,
    ): String? {
        val dataSource = ctx.getBean<DataSource>()
        val service =
            ConfigurationCommandFactory(
                dataSource,
                DataSourceTransactionManager(dataSource),
                ctx.getBean(),
                ctx.getBean(),
                // The message may quote a stored document, so only the kind of failure is shown.
                storageFailure = {
                    err.println("dp-admin: ${host.name} storage failed (${FailureShape.cause(it)}) sql_state=${FailureShape.sqlState(it)}")
                },
            ).host()
        val request = ConfigurationRequest(host.caller, UUID.randomUUID())
        val answer =
            when (host) {
                HostRequest.Export -> service.export(request)
                is HostRequest.Reset -> service.reset(request, host.command, host.proposal)
                is HostRequest.Rotate -> service.rotate(request, host.command, host.backupReference)
            }
        return when (answer) {
            is ConfigurationAnswer.Given -> {
                output.writeValueAsString(answer.payload)
            }

            is ConfigurationAnswer.Refused -> {
                err.println("dp-admin: ${host.name} refused ${describe(answer.refusal)}")
                null
            }
        }
    }

    fun printUsageLines(err: PrintStream) {
        val mutation = "$OPERATOR <text> $REASON <text> $GENERATION <uuid> $REVISION <positive-int> $OPERATION <uuid>"
        err.println("  dp-admin config-export")
        err.println("  dp-admin config-reset $mutation  (proposal on stdin)")
        err.println("  dp-admin config-rotate-generation $mutation $BACKUP <text>")
    }

    private fun describe(refusal: ConfigurationRefusal): String =
        listOfNotNull(
            "(${refusal.code.wire}): reason=${refusal.reason.wire}",
            refusal.key?.let { "key=$it" },
            refusal.head?.let { "generation=${it.generation} revision=${it.revision}" },
            "correlation_id=${refusal.correlationId}",
        ).joinToString(" ")

    private fun parseReset(
        rest: List<String>,
        stdin: InputStream,
    ): HostRequest? {
        val flags = flags(rest, mutationFlags) ?: return null
        val caller = caller(flags) ?: return null
        val command = command(flags) ?: return null
        // One byte more than the limit, so that the service can tell a longer document from a full one.
        val proposal = stdin.readNBytes(ConfigurationProposal.MAX_BYTES + 1)
        // A full sentinel is longer than any accepted document whatever it holds, so the service refuses it as one.
        val missing = proposal.size <= ConfigurationProposal.MAX_BYTES && proposal.all(::isJsonWhitespace)
        return HostRequest.Reset(caller, command, proposal).takeUnless { missing }
    }

    private fun parseRotate(rest: List<String>): HostRequest? {
        val flags = flags(rest, mutationFlags + BACKUP) ?: return null
        val caller = caller(flags)
        val command = command(flags)
        val backup = flags.getValue(BACKUP).takeIf { HostText.accepts(it, HostText.MAX_BACKUP_REFERENCE) }
        return if (caller == null || command == null || backup == null) null else HostRequest.Rotate(caller, command, backup)
    }

    private fun caller(flags: Map<String, String>): ConfigurationCaller.Host? =
        flags.getValue(OPERATOR).takeIf { HostText.accepts(it, HostText.MAX_OPERATOR) }?.let(ConfigurationCaller::Host)

    private fun command(flags: Map<String, String>): HostCommand? {
        val base = base(flags)
        val operation = ConfigurationTag.uuid(flags.getValue(OPERATION))
        val reason = flags.getValue(REASON).takeIf { HostText.accepts(it, HostText.MAX_REASON) }
        return if (base == null || operation == null || reason == null) null else HostCommand(base, operation, reason)
    }

    private fun base(flags: Map<String, String>): ConfigurationHead? {
        val generation = ConfigurationTag.uuid(flags.getValue(GENERATION))
        val revision = flags.getValue(REVISION).takeIf(revisionForm::matches)?.toLongOrNull()
        return if (generation == null || revision == null) null else ConfigurationHead(generation, revision)
    }

    /** Every one of [names] exactly once with its value as typed, and nothing else. */
    private fun flags(
        rest: List<String>,
        names: Set<String>,
    ): Map<String, String>? {
        val pairs = rest.chunked(2).filter { it.size == 2 }.map { (name, value) -> name to value }
        return pairs.toMap().takeIf { rest.size == 2 * names.size && it.keys == names }
    }

    /** Never blocks: input that arrives later is not waited for, and a closed stream holds none. */
    private fun hasInput(stdin: InputStream): Boolean =
        try {
            stdin.available() > 0
        } catch (_: IOException) {
            false
        }

    private fun isJsonWhitespace(byte: Byte): Boolean = byte.toInt().toChar() in " \t\r\n"
}
