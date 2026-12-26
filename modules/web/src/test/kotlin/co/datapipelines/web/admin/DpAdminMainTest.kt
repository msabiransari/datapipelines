package co.datapipelines.web.admin

import co.datapipelines.auth.MfaConfiguration
import co.datapipelines.auth.MfaFactorResetHooksConfiguration
import co.datapipelines.web.configuration.ConfigurationCatalogConfiguration
import co.datapipelines.web.configuration.ConfigurationStartupFactory
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.sql.SQLException

/**
 * Unit proofs for `DpAdminMain`:
 * - C10a: both [MfaConfiguration] and [DpAdminMain.DpAdminContext] import
 *   [MfaFactorResetHooksConfiguration] so the web and CLI issuers share one hook source.
 * - C12a: [DpAdminMain.reportFailure] redacts exception messages when any cause is a storage
 *   exception (`DataAccessException`, `TransactionException`, `SQLException`), printing only class
 *   and SQLState, while keeping configuration/startup messages readable.
 */
class DpAdminMainTest {
    @Test
    fun `web MfaConfiguration and CLI DpAdminContext both import MfaFactorResetHooksConfiguration (#1237 r9 C10a)`() {
        val webImports = checkNotNull(MfaConfiguration::class.java.getAnnotation(Import::class.java)).value.toList()
        val cliImports = checkNotNull(DpAdminMain.DpAdminContext::class.java.getAnnotation(Import::class.java)).value.toList()

        webImports shouldContain MfaFactorResetHooksConfiguration::class
        cliImports shouldContain MfaFactorResetHooksConfiguration::class
    }

    @Test
    fun `the CLI context takes the build's settings catalog without the startup beans (#1361)`() {
        val cliImports = checkNotNull(DpAdminMain.DpAdminContext::class.java.getAnnotation(Import::class.java)).value.toList()

        cliImports shouldContain ConfigurationCatalogConfiguration::class
        cliImports shouldNotContain ConfigurationStartupFactory::class
    }

    @Test
    fun `config-preflight takes no argument and an argument is a usage error with an empty stdout (#1361)`() {
        for (rest in listOf("--json", "input.yml", "")) {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            DpAdminMain.execute(arrayOf("config-preflight", rest), PrintStream(out), PrintStream(err)) shouldBe 2
            out.size() shouldBe 0
            err.toString(StandardCharsets.UTF_8).lines() shouldContain "  dp-admin config-preflight"
        }
    }

    @Test
    fun `reportFailure hides storage exception message and prints class and SQLState while preserving config errors (#1237 r9 C12a)`() {
        val sentinel = "SENTINEL-TOKEN-DIGEST-DO-NOT-PRINT-1237"
        val sqlEx = SQLException("DETAIL: Key (token_digest)=($sentinel) already exists.", "23505")
        val wrapped = DataIntegrityViolationException("could not execute statement: $sentinel", sqlEx)

        val storageBuf = ByteArrayOutputStream()
        DpAdminMain.reportFailure(PrintStream(storageBuf, true, StandardCharsets.UTF_8), wrapped)
        val storageLine = storageBuf.toString(StandardCharsets.UTF_8)
        storageLine shouldContain "DataIntegrityViolationException"
        storageLine shouldContain "sql_state=23505"
        storageLine.contains(sentinel) shouldBe false

        val configBuf = ByteArrayOutputStream()
        DpAdminMain.reportFailure(
            PrintStream(configBuf, true, StandardCharsets.UTF_8),
            IllegalStateException("datapipelines.db.encryption-key must be configured"),
        )
        val configLine = configBuf.toString(StandardCharsets.UTF_8)
        configLine shouldContain "IllegalStateException"
        configLine shouldContain "datapipelines.db.encryption-key must be configured"
    }

    @Test
    fun `reportFailure redacts a cause chain that exceeds the traversal limit`() {
        val sentinel = "SYNTHETIC-LONG-CHAIN-MESSAGE"
        var failure: Throwable = SQLException(sentinel, "23505")
        repeat(17) { failure = IllegalStateException(sentinel, failure) }

        assertBoundedDiagnostic(failure)
    }

    @Test
    fun `reportFailure redacts a cyclic cause chain`() {
        val sentinel = "SYNTHETIC-CYCLIC-CHAIN-MESSAGE"
        val first = IllegalStateException(sentinel)
        val second = IllegalArgumentException(sentinel, first)
        first.initCause(second)

        assertBoundedDiagnostic(first)
    }

    private fun assertBoundedDiagnostic(failure: Throwable) {
        val buffer = ByteArrayOutputStream()
        DpAdminMain.reportFailure(PrintStream(buffer, true, StandardCharsets.UTF_8), failure)
        val diagnostic = buffer.toString(StandardCharsets.UTF_8)
        diagnostic.contains("IllegalStateException") shouldBe true
        diagnostic.contains(checkNotNull(failure.message)) shouldBe false
        (diagnostic.trimEnd() == "dp-admin: failed (IllegalStateException) sql_state=none") shouldBe true
    }
}
