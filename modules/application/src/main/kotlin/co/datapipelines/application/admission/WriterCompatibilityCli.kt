package co.datapipelines.application.admission

import co.datapipelines.authorization.WriterCompatibilityStatus
import java.io.OutputStream
import java.io.PrintStream
import kotlin.system.exitProcess

/**
 * Operator compatibility verifier for the packaged PostgreSQL writer settlement v1 contract (#1285 §A.3).
 *
 * Runs outside Spring Boot from the packaged jar via `scripts/check-write-settlement.sh`:
 * - reads ONLY `DP_WRITER_JDBC_URL`, `DP_WRITER_USER`, `DP_WRITER_PASSWORD` from the environment,
 * - rejects command-line arguments and credentials embedded in the JDBC URL,
 * - prints ONLY `OK writer_contract_version=1` on stdout (empty stderr) with exit 0,
 * - prints ONLY `INCOMPATIBLE` on stderr (empty stdout) with exit 1,
 * - prints ONLY `UNAVAILABLE` on stderr (empty stdout) with exit 2,
 * - never prints connection details, SQL statements, or credentials.
 */
object WriterCompatibilityCli {
    const val ENV_JDBC_URL = "DP_WRITER_JDBC_URL"
    const val ENV_USER = "DP_WRITER_USER"
    const val ENV_PASSWORD = "DP_WRITER_PASSWORD"

    const val EXIT_OK = 0
    const val EXIT_INCOMPATIBLE = 1
    const val EXIT_UNAVAILABLE = 2

    @JvmStatic
    fun main(args: Array<String>) {
        val realOut = System.out
        val realErr = System.err
        val sink = PrintStream(OutputStream.nullOutputStream())
        System.setOut(sink)
        System.setErr(sink)
        exitProcess(run(args, System.getenv(), realOut, realErr))
    }

    /** Executes the verification contract using [args] and [env], writing strictly to [out] or [err]. */
    fun run(
        args: Array<String>,
        env: Map<String, String>,
        out: PrintStream,
        err: PrintStream,
        verifier: WriterSettlementVerifier = WriterSettlementVerifier(),
    ): Int {
        val inputs = parseInputs(args, env)
        if (inputs == null) {
            err.println("UNAVAILABLE")
            return EXIT_UNAVAILABLE
        }
        val report =
            try {
                verifier.verifyEndpoint(inputs.jdbcUrl, inputs.user, inputs.password)
            } catch (
                @Suppress("TooGenericExceptionCaught") _: Exception,
            ) {
                err.println("UNAVAILABLE")
                return EXIT_UNAVAILABLE
            }
        return when (report.compatibility.status) {
            WriterCompatibilityStatus.OK -> {
                out.println("OK writer_contract_version=${report.compatibility.writerContractVersion}")
                EXIT_OK
            }

            WriterCompatibilityStatus.INCOMPATIBLE -> {
                err.println("INCOMPATIBLE")
                EXIT_INCOMPATIBLE
            }

            WriterCompatibilityStatus.UNAVAILABLE -> {
                err.println("UNAVAILABLE")
                EXIT_UNAVAILABLE
            }
        }
    }

    private fun parseInputs(
        args: Array<String>,
        env: Map<String, String>,
    ): CliInputs? {
        if (args.isNotEmpty()) return null
        val url = env[ENV_JDBC_URL]?.trim()
        val user = env[ENV_USER]?.trim()
        val password = env[ENV_PASSWORD]
        val missing = url.isNullOrEmpty() || user.isNullOrEmpty() || password.isNullOrEmpty()
        if (missing || WriterSettlementVerifier.containsEmbeddedCredentials(url) || !url.startsWith("jdbc:postgresql:")) {
            return null
        }
        return CliInputs(url, user, password)
    }

    private data class CliInputs(
        val jdbcUrl: String,
        val user: String,
        val password: String,
    )
}
