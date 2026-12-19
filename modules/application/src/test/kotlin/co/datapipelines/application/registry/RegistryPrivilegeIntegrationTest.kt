package co.datapipelines.application.registry

import co.datapipelines.application.MetadataLogins
import co.datapipelines.application.business.BusinessTestBed
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.SQLException

/**
 * A4 b of #1293 round 2 (R2-D10) on a migrated scratch database, asked as the runtime login: no registry table can lose a
 * row, and the audit and version tables cannot be rewritten. "Refused" is SQLSTATE 42501 on that login's own connection.
 */
class RegistryPrivilegeIntegrationTest {
    private val runtime = JdbcTemplate(BusinessTestBed.shared.dataSource)

    @Test
    fun `the runtime login holds no DELETE or TRUNCATE on any registry table, and no UPDATE on the append-only two`() {
        runtime.queryForObject("SELECT current_user", String::class.java) shouldBe MetadataLogins.RUNTIME
        val held =
            TABLES.flatMap { table -> listOf("DELETE", "TRUNCATE").filter { held(table, it) }.map { "$table $it" } } +
                APPEND_ONLY.filter { held(it, "UPDATE") }.map { "$it UPDATE" }
        held.shouldBeEmpty()
        TABLES.size shouldBe TEN_TABLES
        // Control: the same question answers true for what the runtime is meant to hold.
        TABLES.all { held(it, "INSERT") } shouldBe true
    }

    @Test
    fun `a runtime DELETE from the audit table and from client redirects is refused`() {
        listOf("public.auth_registry_audit", "business_auth.client_redirects").forEach { table ->
            val refusal = shouldThrow<DataAccessException> { runtime.update("DELETE FROM $table") }
            withClue("$table -> ${refusal.mostSpecificCause.message}") {
                (refusal.mostSpecificCause as SQLException).sqlState shouldBe INSUFFICIENT_PRIVILEGE
            }
        }
    }

    private fun held(
        table: String,
        privilege: String,
    ): Boolean =
        requireNotNull(runtime.queryForObject("SELECT has_table_privilege(current_user, ?, ?)", Boolean::class.java, table, privilege))

    private companion object {
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val TEN_TABLES = 10

        val APPEND_ONLY = listOf("public.auth_registry_audit", "public.auth_provider_versions")

        val TABLES =
            listOf(
                "public.auth_registry_state",
                "public.auth_providers",
                "public.auth_provider_versions",
                "public.auth_registry_commands",
                "public.auth_registry_audit",
                "business_auth.provider_bindings",
                "business_auth.client_redirects",
                "business_auth.client_audiences",
                "business_auth.admission_scopes",
                "business_auth.service_keys",
            )
    }
}
