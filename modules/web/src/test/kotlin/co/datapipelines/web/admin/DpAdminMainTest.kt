package co.datapipelines.web.admin

import co.datapipelines.auth.MfaConfiguration
import co.datapipelines.auth.MfaFactorResetHooksConfiguration
import io.kotest.matchers.collections.shouldContain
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
}
