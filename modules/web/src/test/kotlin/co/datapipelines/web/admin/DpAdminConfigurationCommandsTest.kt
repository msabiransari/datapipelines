package co.datapipelines.web.admin

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationProposal
import co.datapipelines.web.admin.DpAdminConfigurationCommands.HostRequest
import co.datapipelines.web.configuration.ConfigurationCatalogConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.sql.SQLException
import java.util.UUID
import java.util.function.Supplier
import javax.sql.DataSource

/** What `dp-admin config-export`, `config-reset` and `config-rotate-generation` accept as input, and what a failure says (#1362). */
class DpAdminConfigurationCommandsTest {
    private val generation = "5f0d3c1e-1a2b-4c3d-8e4f-000000000001"
    private val operation = "5f0d3c1e-1a2b-4c3d-8e4f-0000000000b1"
    private val proposal = """{"changes":[{"key":"test.window-days","action":"reset"}]}"""
    private val valid =
        linkedMapOf(
            "--operator" to "on call",
            "--reason" to "wrong window",
            "--expected-generation" to generation,
            "--expected-revision" to "3",
            "--operation-id" to operation,
        )

    private fun Map<String, String>.arguments() = flatMap { (name, value) -> listOf(name, value) }

    private fun reset(
        rest: List<String>,
        input: String = proposal,
    ) = DpAdminConfigurationCommands.parse("config-reset", rest, input.byteInputStream())

    private fun rotate(
        rest: List<String>,
        input: String = "",
    ) = DpAdminConfigurationCommands.parse("config-rotate-generation", rest, input.byteInputStream())

    @Test
    fun `export takes no argument and no input (#1362)`() {
        fun export(
            rest: List<String> = emptyList(),
            stdin: InputStream = InputStream.nullInputStream(),
        ) = DpAdminConfigurationCommands.parse("config-export", rest, stdin)

        export() shouldBe HostRequest.Export
        export(stdin = unreadable) shouldBe HostRequest.Export
        for (rest in listOf(listOf("--json"), listOf(""))) export(rest).shouldBeNull()
        export(stdin = "{}".byteInputStream()).shouldBeNull()
        DpAdminConfigurationCommands.parse("config-save", emptyList(), InputStream.nullInputStream()).shouldBeNull()
    }

    @Test
    fun `reset and rotation carry each value as typed in any flag order (#1362)`() {
        for (rest in listOf(valid.arguments(), valid.entries.reversed().flatMap { listOf(it.key, it.value) })) {
            val request = reset(rest).shouldBeInstanceOf<HostRequest.Reset>()
            request.caller.actor shouldBe "host:on call"
            request.command.base shouldBe ConfigurationHead(UUID.fromString(generation), 3)
            request.command.operationId shouldBe UUID.fromString(operation)
            request.command.reason shouldBe "wrong window"
            request.proposal.decodeToString() shouldBe proposal
        }
        val rotation = rotate((valid + ("--backup-ref" to "vault/7")).arguments()).shouldBeInstanceOf<HostRequest.Rotate>()
        rotation.backupReference shouldBe "vault/7"
        rotation.command.base.revision shouldBe 3
    }

    @Test
    fun `a missing, repeated, unknown or malformed flag is a usage error of both mutations (#1362)`() {
        val invalid =
            valid.keys.map { "no $it" to (valid - it).arguments() } +
                listOf(
                    "repeated" to valid.arguments() + listOf("--reason", "again"),
                    "repeated instead of another" to (valid - "--operator").arguments() + listOf("--reason", "again"),
                    "unknown" to (valid + ("--force" to "yes")).arguments(),
                    "flag without a value" to valid.arguments() + "--operator",
                    "joined" to (valid - "--reason").arguments() + listOf("--reason=again", ""),
                ) +
                listOf(
                    "--operator" to listOf("", " ", "a\nb", "a\u2028b", "a\u0000", "\uD800", "x".repeat(129)),
                    "--reason" to listOf("", "\t", "a\u001Bb", "x".repeat(513)),
                    "--expected-generation" to listOf("1", generation.uppercase(), "$generation ", "1-1-1-1-1"),
                    "--expected-revision" to listOf("0", "-1", "+1", "01", "1.0", " 1", "9223372036854775808", "\u0661"),
                    "--operation-id" to listOf("", operation.uppercase(), "{$operation}"),
                ).flatMap { (flag, values) -> values.map { "$flag <$it>" to (valid + (flag to it)).arguments() } }
        for ((name, rest) in invalid) {
            withClue(name) {
                reset(rest).shouldBeNull()
                rotate(rest + listOf("--backup-ref", "vault/7")).shouldBeNull()
            }
        }
        reset((valid + ("--backup-ref" to "vault/7")).arguments()).shouldBeNull()
        rotate(valid.arguments()).shouldBeNull()
        for (reference in listOf("", "a\nb", "x".repeat(257))) rotate((valid + ("--backup-ref" to reference)).arguments()).shouldBeNull()
    }

    @Test
    fun `text limits count characters and not UTF-16 units (#1362)`() {
        val wide = "\uD83D\uDE00"
        reset((valid + ("--operator" to wide.repeat(128))).arguments()).shouldNotBeNull()
        reset((valid + ("--operator" to wide.repeat(129))).arguments()).shouldBeNull()
        reset((valid + ("--reason" to "é".repeat(512))).arguments()).shouldNotBeNull()
        rotate((valid + ("--backup-ref" to wide.repeat(256))).arguments()).shouldNotBeNull()
    }

    @Test
    fun `reset needs a document and reads one byte past the limit, rotation refuses input (#1362)`() {
        for (blank in listOf("", " \r\n\t")) reset(valid.arguments(), blank).shouldBeNull()
        val long = "x".repeat(ConfigurationProposal.MAX_BYTES + 100)
        reset(valid.arguments(), long).shouldBeInstanceOf<HostRequest.Reset>().proposal.size shouldBe ConfigurationProposal.MAX_BYTES + 1
        rotate((valid + ("--backup-ref" to "vault/7")).arguments(), proposal).shouldBeNull()

        // Wrong flags are refused before the input is touched.
        DpAdminConfigurationCommands.parse("config-reset", emptyList(), unreadable).shouldBeNull()
    }

    @Test
    fun `a blank document at the byte limit is an oversize proposal and not a missing one (#1362)`() {
        reset(valid.arguments(), " ".repeat(ConfigurationProposal.MAX_BYTES)).shouldBeNull()
        val sentinel = reset(valid.arguments(), " ".repeat(ConfigurationProposal.MAX_BYTES + 1)).shouldBeInstanceOf<HostRequest.Reset>()
        sentinel.proposal.size shouldBe ConfigurationProposal.MAX_BYTES + 1
    }

    @Test
    fun `a reset document that cannot be read is one safe line and exit 1 (#1362)`() {
        val broken =
            object : InputStream() {
                override fun read(): Int = throw IOException("password=$CANARY")

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = throw IOException("password=$CANARY")
            }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        DpAdminMain.execute(arrayOf("config-reset") + valid.arguments(), PrintStream(out), PrintStream(err), stdin = broken) shouldBe 1
        out.size() shouldBe 0
        err.toString(Charsets.UTF_8) shouldBe READ_FAILURE + System.lineSeparator()

        // Wrong flags are refused before anything is read, so they are still a usage error on a stream that cannot be read.
        val usageOut = ByteArrayOutputStream()
        val usageErr = ByteArrayOutputStream()
        DpAdminMain.execute(
            arrayOf("config-reset", "--force", "yes"),
            PrintStream(usageOut),
            PrintStream(usageErr),
            stdin = broken,
        ) shouldBe
            2
        usageOut.size() shouldBe 0
        usageErr.toString(Charsets.UTF_8) shouldNotContain READ_FAILURE
    }

    @Test
    fun `a usage error prints every form and nothing the caller typed (#1362)`() {
        for (name in listOf("config-export", "config-reset", "config-rotate-generation")) {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val arguments = arrayOf(name, "--password", CANARY)
            DpAdminMain.execute(arguments, PrintStream(out), PrintStream(err), stdin = CANARY.byteInputStream()) shouldBe 2
            out.size() shouldBe 0
            val usage = err.toString(Charsets.UTF_8)
            for (form in listOf("config-export", "config-reset", "config-rotate-generation")) usage shouldContain "  dp-admin $form"
            usage shouldNotContain CANARY
        }
    }

    @Test
    fun `a storage failure names its class and SQLState and never the message (#1362)`() {
        val broken = mockk<DataSource> { every { connection } throws SQLException("password=$CANARY", "08006") }
        AnnotationConfigApplicationContext().use { context ->
            context.register(ConfigurationCatalogConfiguration::class.java)
            context.registerBean(DataSource::class.java, Supplier { broken })
            context.refresh()
            val rotation = rotate((valid + ("--backup-ref" to "vault/7")).arguments()).shouldNotBeNull()
            for (request in listOf(HostRequest.Export, reset(valid.arguments()).shouldNotBeNull(), rotation)) {
                val err = ByteArrayOutputStream()
                DpAdminConfigurationCommands.run(context, request, PrintStream(err, true, Charsets.UTF_8)).shouldBeNull()
                val diagnostic = err.toString(Charsets.UTF_8)
                diagnostic shouldContain "dp-admin: ${request.name} storage failed ("
                diagnostic shouldContain "sql_state=08006"
                diagnostic shouldContain "dp-admin: ${request.name} refused (unavailable): reason=store_unavailable correlation_id="
                diagnostic shouldNotContain CANARY
            }
        }
    }

    /** Fails if anything reads it, like a stream its owner has closed. */
    private val unreadable =
        object : InputStream() {
            override fun available(): Int = throw IOException("Stream closed")

            override fun read(): Int = error("read before the flags were accepted")
        }

    private companion object {
        const val CANARY = "CANARY-1362-DO-NOT-PRINT"
        const val READ_FAILURE =
            "dp-admin: config-reset could not read its proposal from stdin; nothing was submitted. Run the command again."
    }
}
