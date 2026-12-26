package co.datapipelines.integration

import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** #1338: a standalone installation, whose database has public V79 and no Business schema, withdraws an entry approval. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryStandaloneProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_standalone_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun migratePublicOnly() {
        DpAdminCli.migrateWithSplitLogins(database)
        harness.seedDefaultProvider()
    }

    @Test
    fun `a withdrawal and replacement commit without any statements to the Business schema`() {
        text("SELECT to_regclass('business_auth.clients')::text") shouldBe null
        val superAdmin = RegistryContractFixtures.seedSuperAdmin(harness)
        harness.openReplica().use { base ->
            RegistryContractReplica(base, harness.digests, RegistryContractReplica.newKeyBase64()).use { replica ->
                val approval =
                    replica.systemService
                        .approveEntry(superAdmin, PROVIDER, EntryApproveCommand(1L, "system", "browser", ORIGIN, "$ORIGIN/cb"))
                        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
                        .value
                val command = EntryWithdrawCommand(1L, approval.approvalId, approval.approvalRevision, "standalone", "standalone-1")

                val statements =
                    replica.statements.record {
                        replica.systemService
                            .withdrawEntry(superAdmin, PROVIDER, command)
                            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                    }

                statements.shouldNotBeEmpty()
                statements.count { it.sql.contains("auth_entry_approvals") && it.sql.startsWith("UPDATE") } shouldBe 1
                statements.filter { it.sql.contains("business_auth", ignoreCase = true) }.shouldBeEmpty()
                text("SELECT state FROM public.auth_entry_approvals WHERE approval_id = ?", approval.approvalId) shouldBe "WITHDRAWN"
                text("SELECT state FROM public.write_transitions") shouldBe "completed"
                text("SELECT state FROM public.auth_registry_commands WHERE command_kind = 'entry.withdraw'") shouldBe "APPLIED"

                val replacement =
                    replica.statements.record {
                        replica.systemService
                            .updateProvider(superAdmin, PROVIDER, ProviderUpdateCommand(1L, clientId = "standalone-replacement"))
                            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                    }
                replacement.shouldNotBeEmpty()
                replacement.filter { it.sql.contains("business_auth", ignoreCase = true) }.shouldBeEmpty()
                text("SELECT client_id || ':' || trust_revision FROM public.auth_providers WHERE id = ?", PROVIDER) shouldBe
                    "standalone-replacement:2"
            }
        }
    }

    private fun text(
        sql: String,
        vararg args: Any,
    ): String? = harness.migrator.queryForList(sql, String::class.java, *args).single()

    private companion object {
        val PROVIDER: UUID = RegistryDeployment.SEEDED_PROVIDER
        const val ORIGIN = "https://standalone.example.test"
    }
}
