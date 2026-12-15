package co.datapipelines.authorization

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.system.exitProcess

/** Offline checker for the consumer's versioned projection. */
object CatalogValidator {
    @JvmStatic
    fun main(args: Array<String>) {
        // In a fresh JVM the validator's SLF4J facade reports its missing provider before the wire response.
        System.setProperty("slf4j.internal.verbosity", "ERROR")
        exitProcess(run(args, System.out, System.err))
    }

    /** Runs the same checker without launching a process. */
    fun run(
        args: Array<String>,
        stdout: PrintStream,
        stderr: PrintStream,
    ): Int {
        val bytes = readCatalog(args)
        if (bytes == null) {
            stderr.print("USAGE --catalog <file>\n")
            return 2
        }
        return validate(bytes, stdout, stderr)
    }

    private fun readCatalog(args: Array<String>): ByteArray? {
        if (args.size != 2 || args[0] != "--catalog") return null
        return try {
            val path = Path.of(args[1])
            if (Files.isRegularFile(path)) Files.newInputStream(path).use { it.readNBytes(MAX_CATALOG_BYTES + 1) } else null
        } catch (_: InvalidPathException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun validate(
        bytes: ByteArray,
        stdout: PrintStream,
        stderr: PrintStream,
    ): Int {
        if (bytes.size > MAX_CATALOG_BYTES) return invalid(stderr, ContractViolation("/", "json"))
        val root =
            try {
                ContractJson.mapper.readTree(
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(bytes))
                        .toString(),
                )
            } catch (_: CharacterCodingException) {
                return invalid(stderr, ContractViolation("/", "json"))
            } catch (error: JsonProcessingException) {
                val code = if (error.originalMessage.startsWith("Duplicate field ")) "duplicate" else "json"
                return invalid(stderr, ContractViolation("/", code))
            }
        return report(root, stdout, stderr)
    }

    private fun report(
        root: JsonNode?,
        stdout: PrintStream,
        stderr: PrintStream,
    ): Int {
        if (root == null || root.isMissingNode) return invalid(stderr, ContractViolation("/", "json"))
        val violation = CatalogCodec.validate(root)
        if (violation != null) return invalid(stderr, violation)
        stdout.print(
            "OK schema_version=${ContractVersion.CATALOG} writer_contract_version=${ContractVersion.WRITER} " +
                "operations=${root.path("operations").size()}\n",
        )
        return 0
    }

    private fun invalid(
        stderr: PrintStream,
        issue: ContractViolation,
    ): Int {
        stderr.print("INVALID ${issue.pointer} ${issue.code}\n")
        return 1
    }

    private const val MAX_CATALOG_BYTES = 8 * 1024 * 1024
}
