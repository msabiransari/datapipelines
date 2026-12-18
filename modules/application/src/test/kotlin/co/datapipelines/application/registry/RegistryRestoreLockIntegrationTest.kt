package co.datapipelines.application.registry

import co.datapipelines.application.business.RecordedStatement
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** C5 a records the SQL lock order in both restore transactions on PostgreSQL. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryRestoreLockIntegrationTest {
    private val rig = RegistryRig()
    private val registry = rig.business

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `C5 a - provider binding restore locks provider and client before binding`() {
        val operator = rig.callers.live(rig.biz.bootstrapAdmin())
        val client = client(operator)
        val created =
            registry
                .createProviderBinding(operator, ProviderBindingCreateCmd(RegistryRig.SEEDED_PROVIDER, client, AUDIENCE, "SSO"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                .value
        val disabled =
            registry
                .updateProviderBinding(operator, created.id, ProviderBindingUpdateCmd(created.revision, state = "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                .value
        val sql =
            rig.bed.dataSource.record {
                registry
                    .updateProviderBinding(operator, created.id, ProviderBindingUpdateCmd(disabled.revision, state = "ACTIVE"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            }
        assertLocks(sql, listOf("public.auth_providers", "business_auth.clients"), "business_auth.provider_bindings")
    }

    @Test
    fun `C5 a - admission restore locks principal and client before admission`() {
        val admin = rig.biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val created = admission(operator, client(operator), rig.biz.human(admin))
        val disabled =
            registry
                .updateAdmission(operator, created.id, AdmissionUpdateCmd(created.revision, "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val sql =
            rig.bed.dataSource.record {
                registry
                    .updateAdmission(operator, created.id, AdmissionUpdateCmd(disabled.revision, "ACTIVE"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            }
        assertLocks(sql, listOf("business_auth.principals", "business_auth.clients"), "business_auth.client_admissions")
    }

    @Test
    fun `C5 a - tenant binding restore locks tenant and admission before scope`() {
        val admin = rig.biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val principal = rig.biz.human(admin)
        val tenant = BusinessSeedPins.DEFAULT_TENANT_ID
        rig.biz.member(admin, tenant, principal)
        val parent = admission(operator, client(operator), principal)
        val created =
            registry
                .createTenantBinding(operator, TenantBindingCreateCmd(parent.id, "tenant", tenant))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessAdmissionScopeRow>>()
                .value
        val disabled =
            registry
                .updateTenantBinding(operator, created.id, TenantBindingUpdateCmd(created.revision, "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessAdmissionScopeRow>>()
                .value
        val sql =
            rig.bed.dataSource.record {
                registry
                    .updateTenantBinding(operator, created.id, TenantBindingUpdateCmd(disabled.revision, "ACTIVE"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            }
        assertLocks(sql, listOf("business_auth.tenants", "business_auth.client_admissions"), "business_auth.admission_scopes")
    }

    private fun assertLocks(
        statements: List<RecordedStatement>,
        parents: List<String>,
        child: String,
    ) {
        val locks =
            statements.mapNotNull { statement ->
                val sql = statement.sql.lowercase()
                val parent = parents.firstOrNull { "from $it" in sql && "for share" in sql }
                val locked = parent ?: child.takeIf { "from $it" in sql && "for update" in sql }
                locked?.also { statement.autoCommit shouldBe false }
            }
        val pass = parents + child
        locks shouldContainExactly (pass + pass)
    }

    private fun client(operator: BusinessBrowserPrincipal): UUID =
        registry
            .createClient(
                operator,
                ClientCreateCmd(
                    code = "restore-locks",
                    displayName = "Restore locks",
                    kind = "browser",
                    browserOrigin = "https://example.test",
                    redirects = listOf("https://example.test/return"),
                    audiences = listOf(AUDIENCE),
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value.client.id

    private fun admission(
        operator: BusinessBrowserPrincipal,
        client: UUID,
        subject: UUID,
    ): BusinessClientAdmissionRow =
        registry
            .createAdmission(operator, AdmissionCreateCmd(client, subject, AUDIENCE))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
            .value

    private companion object {
        const val AUDIENCE = "restore-locks"
    }
}
