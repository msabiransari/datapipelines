package co.datapipelines.application.admission

import co.datapipelines.authorization.WriterCompatibilityResult
import co.datapipelines.authorization.WriterCompatibilityStatus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets

class WriterCompatibilityCliTest {
    private val validEnv =
        mapOf(
            WriterCompatibilityCli.ENV_JDBC_URL to "jdbc:postgresql://127.0.0.1:5432/writer_db",
            WriterCompatibilityCli.ENV_USER to "writer_runtime",
            WriterCompatibilityCli.ENV_PASSWORD to "super-secret-password",
        )

    @Test
    fun `returns exit 0 and exact stdout on compatible writer`() {
        val verifier = mockk<WriterSettlementVerifier>()
        every { verifier.verifyEndpoint(any(), any(), any(), any(), any()) } returns
            WriterVerificationReport(WriterCompatibilityResult(WriterCompatibilityStatus.OK, 1))

        val (exit, out, err) = invoke(emptyArray(), validEnv, verifier)
        exit shouldBe WriterCompatibilityCli.EXIT_OK
        out shouldBe "OK writer_contract_version=1\n"
        err.shouldBeEmpty()
    }

    @Test
    fun `returns exit 1 and exact stderr on incompatible writer`() {
        val verifier = mockk<WriterSettlementVerifier>()
        every { verifier.verifyEndpoint(any(), any(), any(), any(), any()) } returns
            WriterVerificationReport(WriterCompatibilityResult(WriterCompatibilityStatus.INCOMPATIBLE, null, "drift"))

        val (exit, out, err) = invoke(emptyArray(), validEnv, verifier)
        exit shouldBe WriterCompatibilityCli.EXIT_INCOMPATIBLE
        out.shouldBeEmpty()
        err shouldBe "INCOMPATIBLE\n"
    }

    @Test
    fun `returns exit 2 and exact stderr on unavailable writer or unexpected exception`() {
        val unavailable = mockk<WriterSettlementVerifier>()
        every { unavailable.verifyEndpoint(any(), any(), any(), any(), any()) } returns
            WriterVerificationReport(WriterCompatibilityResult(WriterCompatibilityStatus.UNAVAILABLE, null, "down"))

        val (exit1, out1, err1) = invoke(emptyArray(), validEnv, unavailable)
        exit1 shouldBe WriterCompatibilityCli.EXIT_UNAVAILABLE
        out1.shouldBeEmpty()
        err1 shouldBe "UNAVAILABLE\n"

        val throwing = mockk<WriterSettlementVerifier>()
        every { throwing.verifyEndpoint(any(), any(), any(), any(), any()) } throws IllegalStateException("jdbc:postgresql://secret")

        val (exit2, out2, err2) = invoke(emptyArray(), validEnv, throwing)
        exit2 shouldBe WriterCompatibilityCli.EXIT_UNAVAILABLE
        out2.shouldBeEmpty()
        err2 shouldBe "UNAVAILABLE\n"
    }

    @Test
    fun `rejects arguments, missing env, non-postgres URL, and embedded credentials without leaking secrets`() {
        val verifier = mockk<WriterSettlementVerifier>(relaxed = true)
        val cases =
            listOf(
                arrayOf("--extra") to validEnv,
                emptyArray<String>() to emptyMap(),
                emptyArray<String>() to validEnv - WriterCompatibilityCli.ENV_PASSWORD,
                emptyArray<String>() to (validEnv + (WriterCompatibilityCli.ENV_JDBC_URL to "jdbc:h2:mem:test")),
                emptyArray<String>() to
                    (validEnv + (WriterCompatibilityCli.ENV_JDBC_URL to "jdbc:postgresql://host/db?password=leak")),
                emptyArray<String>() to
                    (validEnv + (WriterCompatibilityCli.ENV_JDBC_URL to "jdbc:postgresql://user:leak@host/db")),
            )
        for ((args, env) in cases) {
            val (exit, out, err) = invoke(args, env, verifier)
            exit shouldBe WriterCompatibilityCli.EXIT_UNAVAILABLE
            out.shouldBeEmpty()
            err shouldBe "UNAVAILABLE\n"
        }
    }

    private fun invoke(
        args: Array<String>,
        env: Map<String, String>,
        verifier: WriterSettlementVerifier,
    ): Triple<Int, String, String> {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val exit =
            WriterCompatibilityCli.run(
                args = args,
                env = env,
                out = PrintStream(outBuf, true, StandardCharsets.UTF_8),
                err = PrintStream(errBuf, true, StandardCharsets.UTF_8),
                verifier = verifier,
            )
        return Triple(
            exit,
            outBuf.toString(StandardCharsets.UTF_8),
            errBuf.toString(StandardCharsets.UTF_8),
        )
    }
}
