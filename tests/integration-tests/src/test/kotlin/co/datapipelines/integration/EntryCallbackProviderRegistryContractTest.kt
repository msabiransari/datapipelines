package co.datapipelines.integration

import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager

/**
 * #1338: the position of a sign-in callback, which resolved an entry earlier and must ask again before every effect, and
 * a System administrator whose second factor moved while the entry command waited. Two replicas throughout.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryCallbackProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_callback_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `a callback resolved before withdrawal stays withdrawn after provider replacement and restart`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ec-trust")
            val one = lineage(provider.id, "ec-trust-1")
            settleLineageWrite(admitLineage(one, r2), r2)
            val before = provisioned()
            one.recheckOn(r2) shouldBe RESOLVED

            val withdrawal = one.withdrawCommand()
            r1.systemService
                .withdrawEntry(superAdmin, provider.id, withdrawal)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            r1.systemService
                .updateProvider(superAdmin, provider.id, ProviderUpdateCommand(provider.revision, clientId = "client-ec-replaced"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

            listOf(r2, r1).forEach { replica ->
                one.recheckOn(replica) shouldBe WITHDRAWN
                admit(one.dependant, replica) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            }
            onFreshReplica { replica ->
                one.recheckOn(replica) shouldBe WITHDRAWN
                admit(one.dependant, replica) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            }
            provisioned() shouldBe before
        }
    }

    @Test
    fun `a recheck that reads before the withdrawal commits still resolves, and the write after the commit is denied`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ec-before").id
            val one = lineage(provider, "ec-before-1")
            val write = writeCommand(one.dependant, r2)
            r2.baseReplica.admissionStore.provisionFences(write.fenceTargets.map(harness.digests::fenceKey))
            val before = provisioned()
            var early = ""

            val (withdrawn, admission) =
                race(
                    fenceLockSql(one.approvalFence),
                    first = { r1.systemService.withdrawEntry(superAdmin, provider, one.withdrawCommand()) },
                    second = { r2.baseReplica.admissionStore.admit(write) },
                    whileWaiting = { early = one.recheckOn(r2) },
                )

            early shouldBe RESOLVED
            withdrawn.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            admission shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            listOf(one.recheckOn(r2), onFreshReplica { one.recheckOn(it) }) shouldBe listOf(WITHDRAWN, WITHDRAWN)
            provisioned() shouldBe before
        }
    }

    @Test
    fun `a recheck that started earlier but reads after the withdrawal commits is denied`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ec-after").id
            val one = lineage(provider, "ec-after-1")
            val before = provisioned()
            one.recheckOn(r2) shouldBe RESOLVED

            val (late, withdrawn) =
                harness.whileReadWaits(
                    "business_auth.client_entries",
                    read = { one.recheckOn(r2) },
                    meanwhile = { r1.systemService.withdrawEntry(superAdmin, provider, one.withdrawCommand()) },
                )

            withdrawn.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe RegistryCommandOutcome.HTTP_OK
            late shouldBe WITHDRAWN
            admit(one.dependant, r2) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            onFreshReplica { one.recheckOn(it) } shouldBe WITHDRAWN
            provisioned() shouldBe before
        }
    }

    @Test
    fun `an approval waiting behind an MFA epoch advance answers 401 and approves nothing`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ec-mfa-approve")
            val origin = "https://ec-mfa.example"
            val command = EntryApproveCommand(provider.revision, "business", "browser", origin, "$origin/cb", "ec-mfa-approve")
            staleMfa { admin -> r2.systemService.approveEntry(admin, provider.id, command) }
            count("public.auth_entry_approvals") shouldBe 1L
        }
    }

    @Test
    fun `a withdrawal waiting behind an MFA epoch advance answers 401 and closes nothing`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ec-mfa-withdraw").id
            val one = lineage(provider, "ec-mfa-withdraw-1")
            val command = one.withdrawCommand()
            staleMfa { admin -> r2.systemService.withdrawEntry(admin, provider, command) }
            one.recheckOn(r1) shouldBe WITHDRAWN
        }
    }

    /**
     * [command] waits for the System registry lock while the caller's second factor is replaced under it: 401 and no row
     * changed. The same command after a sign-in under the new epoch is the control.
     */
    private fun RegistryDeployment.staleMfa(command: (AuthenticatedPrincipal) -> RegistryCommandOutcome<*>) {
        val before = authorityRows()
        val (_, refused) = race(RegistryDeployment.LOCK_SYSTEM_STATE, first = { advanceMfaEpoch() }, second = { command(superAdmin) })

        val rejected = refused.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        (rejected.status to rejected.code) shouldBe (HTTP_UNAUTHORIZED to "auth.mfa_required")
        authorityRows() shouldBe before

        val epoch = requireNotNull(superAdmin.mfaEpoch) + 1
        val signIn = E2eSession.openSignIn(harness.migrator, superAdmin.userId, epoch)
        val current = superAdmin.copy(mfaEpoch = epoch, ceremonyId = signIn)
        command(current).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    private fun RegistryDeployment.advanceMfaEpoch() {
        DriverManager.getConnection(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password).use { conn ->
            conn.autoCommit = false
            conn.prepareStatement(RegistryDeployment.LOCK_SYSTEM_STATE).use { it.executeQuery().close() }
            conn.prepareStatement("UPDATE public.member_authenticators SET epoch = epoch + 1 WHERE member_id = ?").use { st ->
                st.setObject(1, superAdmin.userId)
                st.executeUpdate() shouldBe 1
            }
            conn.commit()
        }
    }

    /** Every approval, System command receipt, transition and fence, whole. */
    private fun authorityRows(): List<String> =
        listOf("auth_entry_approvals", "auth_registry_commands", "write_transitions", "write_fences").flatMap { table ->
            harness.migrator.queryForList("SELECT '$table ' || t::text FROM public.$table t ORDER BY 1", String::class.java).map {
                checkNotNull(it) { "the query selects only non-null values" }
            }
        }

    /** A replica started after the command independently reads the persisted answer. */
    private fun <T> RegistryDeployment.onFreshReplica(check: (RegistryContractReplica) -> T): T =
        harness.openReplica().use { base ->
            RegistryContractReplica(base, harness.digests, RegistryContractReplica.newKeyBase64()).use(check)
        }

    /** What a callback must never create on the strength of an old resolution. */
    private fun RegistryDeployment.provisioned(): List<Long> =
        listOf(
            "public.auth_directory_inventory",
            "public.users",
            "business_auth.client_admissions",
            "business_auth.sessions",
            "business_auth.command_receipts",
            "public.write_admissions",
        ).map { count(it) }

    private companion object {
        const val WITHDRAWN = "entry_approval_withdrawn"
        const val HTTP_UNAUTHORIZED = 401
    }
}
