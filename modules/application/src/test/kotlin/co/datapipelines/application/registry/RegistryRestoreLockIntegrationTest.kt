package co.datapipelines.application.registry

import co.datapipelines.application.business.RecordedStatement
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * C5 a and F4 (#1293 r5, R5-D11): the SQL lock order of the three restores on PostgreSQL. The routing pass reads without a
 * row lock; an authorized caller's parents and row are locked under the anchor; a refused caller locks only the anchor.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryRestoreLockIntegrationTest {
    private val rig = RegistryRig()
    private val registry = rig.business

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `F4 - provider binding restore by an authorized caller locks provider and client before binding, all under the anchor`() {
        val sql = bindingRestore(authorized = true)
        assertLocksUnderAnchor(sql, listOf("public.auth_providers", "business_auth.clients"), "business_auth.provider_bindings")
    }

    @Test
    fun `F4 - provider binding restore by a refused caller takes no lock but the anchor`() {
        assertAnchorOnly(bindingRestore(false))
    }

    @Test
    fun `F4 - admission restore by an authorized caller locks principal and client before admission, all under the anchor`() {
        val sql = admissionRestore(authorized = true)
        assertLocksUnderAnchor(sql, listOf("business_auth.principals", "business_auth.clients"), "business_auth.client_admissions")
    }

    @Test
    fun `F4 - admission restore by a refused caller takes no lock but the anchor`() {
        assertAnchorOnly(admissionRestore(false))
    }

    @Test
    fun `F4 - tenant binding restore by an authorized caller locks tenant and admission before scope, all under the anchor`() {
        val sql = scopeRestore(authorized = true)
        assertLocksUnderAnchor(sql, listOf("business_auth.tenants", "business_auth.client_admissions"), "business_auth.admission_scopes")
    }

    @Test
    fun `F4 - tenant binding restore by a refused caller takes no lock but the anchor`() {
        assertAnchorOnly(scopeRestore(false))
    }

    private fun bindingRestore(authorized: Boolean): List<RecordedStatement> {
        val admin = rig.biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val created =
            registry
                .createProviderBinding(operator, ProviderBindingCreateCmd(RegistryRig.SEEDED_PROVIDER, client(operator), AUDIENCE, "SSO"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                .value
        val disabled =
            registry
                .updateProviderBinding(operator, created.id, ProviderBindingUpdateCmd(created.revision, state = "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                .value
        val caller = if (authorized) operator else rig.callers.holding(admin, BusinessSeedPins.SERVICES_MANAGE_ID)
        return recordRestore(authorized) {
            registry.updateProviderBinding(caller, created.id, ProviderBindingUpdateCmd(disabled.revision, state = "ACTIVE"))
        }
    }

    private fun admissionRestore(authorized: Boolean): List<RecordedStatement> {
        val admin = rig.biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val created = admission(operator, client(operator), rig.biz.human(admin))
        val disabled =
            registry
                .updateAdmission(operator, created.id, AdmissionUpdateCmd(created.revision, "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val caller = if (authorized) operator else rig.callers.holding(admin, BusinessSeedPins.PROVIDERS_CONFIGURE_ID)
        return recordRestore(authorized) { registry.updateAdmission(caller, created.id, AdmissionUpdateCmd(disabled.revision, "ACTIVE")) }
    }

    private fun scopeRestore(authorized: Boolean): List<RecordedStatement> {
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
        val caller = if (authorized) operator else rig.callers.holding(admin, BusinessSeedPins.PROVIDERS_CONFIGURE_ID)
        return recordRestore(authorized) {
            registry.updateTenantBinding(caller, created.id, TenantBindingUpdateCmd(disabled.revision, "ACTIVE"))
        }
    }

    private fun recordRestore(
        authorized: Boolean,
        restore: () -> RegistryCommandOutcome<*>,
    ): List<RecordedStatement> =
        rig.bed.dataSource.record {
            val outcome = restore()
            if (authorized) {
                outcome.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            } else {
                outcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe HTTP_FORBIDDEN
            }
        }

    /** The refused caller: the anchor is recorded (floor), and it is the only statement that locks a row. */
    private fun assertAnchorOnly(statements: List<RecordedStatement>) {
        val anchor = anchorIndex(statements)
        statements.withIndex().filter { (i, it) -> i != anchor && it.locks() }.map { it.value.sql } shouldBe emptyList()
    }

    /**
     * The authorized caller: every row lock is taken after the anchor, parents FOR SHARE before the row FOR UPDATE, once each
     * (the routing pass locks nothing, R5-D11). The one lock before the anchor is the restore's own fence row, which A1 o's
     * global order puts ahead of the anchor.
     */
    private fun assertLocksUnderAnchor(
        statements: List<RecordedStatement>,
        parents: List<String>,
        child: String,
    ) {
        val anchor = anchorIndex(statements)
        val before = statements.take(anchor).filter { it.locks() }.map { it.sql.lowercase() }
        before.all { "from write_fences" in it } shouldBe true
        val rowLocks =
            statements.withIndex().mapNotNull { (i, statement) ->
                val sql = statement.sql.lowercase()
                val parent = parents.firstOrNull { "from $it" in sql && "for share" in sql }
                (parent ?: child.takeIf { "from $it" in sql && "for update" in sql })?.let { i to it }
            }
        rowLocks.forEach { (i, _) -> (i > anchor) shouldBe true }
        rowLocks.size shouldBeGreaterThanOrEqual 2
        rowLocks.map { it.second } shouldContainExactly (parents + child)
    }

    private fun anchorIndex(statements: List<RecordedStatement>): Int {
        val index = statements.indexOfFirst { it.sql.lowercase().let { s -> "from business_auth.installation" in s && "for update" in s } }
        (index >= 0) shouldBe true
        return index
    }

    private fun RecordedStatement.locks(): Boolean = sql.lowercase().let { "for share" in it || "for update" in it }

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
        const val HTTP_FORBIDDEN = 403
        const val AUDIENCE = "restore-locks"
    }
}
