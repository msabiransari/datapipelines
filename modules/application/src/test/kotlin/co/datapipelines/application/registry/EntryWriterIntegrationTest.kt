package co.datapipelines.application.registry

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessProviderBindingRow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * #1338 for #1298: the private R5 entry writer binds only an R5 intent its verifier accepts, only inside the caller's
 * transaction, never with a sibling or a fixed tenant; a first use binds only a pristine installation and a repair only
 * one with history. Every refusal writes nothing. The closure reader proves nothing without a recorded end.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryWriterIntegrationTest {
    private val rig = RegistryRig()
    private val accepting = rig.businessOver(rig.bed.authority, r5Verifier = R5HostVerifier { true })
    private val tx = TransactionTemplate(rig.bed.transactionManager)

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `an intent the writer may not take is refused before anything is read or written`() {
        val one = world().pair("one")
        val writer = accepting.entryWriter.shouldNotBeNull()
        val management = VerifiedEntryIntent.Management(one.values(), UUID.randomUUID())

        refusal(inTx(writer, management)) shouldBe (FORBIDDEN to JdbcEntryWriter.MANAGEMENT_INTENT)
        val firstUse = VerifiedEntryIntent.FirstUse(one.values(), ATTESTATION)
        refusal(writer.bind(firstUse)) shouldBe (CONFLICT to JdbcEntryWriter.TRANSACTION_REQUIRED)
        val sibling = one.values().copy(siblingEntryId = UUID.randomUUID(), expectedSiblingRevision = 1L)
        refusal(inTx(writer, VerifiedEntryIntent.FirstUse(sibling, ATTESTATION))) shouldBe (FORBIDDEN to "r5_sibling_forbidden")
        val halfSibling = one.values().copy(expectedSiblingRevision = 1L)
        refusal(inTx(writer, VerifiedEntryIntent.FirstUse(halfSibling, ATTESTATION))) shouldBe (FORBIDDEN to "r5_sibling_forbidden")
        val fixed = one.values().copy(fixedTenantId = UUID.randomUUID())
        refusal(inTx(writer, VerifiedEntryIntent.Repair(fixed, ATTESTATION))) shouldBe (FORBIDDEN to "r5_fixed_tenant_forbidden")
        // The production default verifies nothing: every R5 intent is refused until #1298 installs its verifier.
        val failClosed = rig.business.entryWriter.shouldNotBeNull()
        refusal(inTx(failClosed, firstUse)) shouldBe (FORBIDDEN to JdbcEntryWriter.R5_NOT_VERIFIED)

        rig.count("business_auth.client_entries") shouldBe 0
        rig.count("business_auth.applications") shouldBe 0
    }

    @Test
    fun `a first use binds only a pristine installation and a repair only one with history`() {
        val world = world()
        val one = world.pair("one")
        val two = world.pair("two")
        val writer = accepting.entryWriter.shouldNotBeNull()

        refusal(inTx(writer, VerifiedEntryIntent.Repair(one.values(), ATTESTATION))) shouldBe (CONFLICT to "repair_requires_history")
        rig.count("business_auth.client_entries") shouldBe 0

        val first = inTx(writer, VerifiedEntryIntent.FirstUse(one.values(), ATTESTATION)).shouldBeInstanceOf<EntryBindOutcome.Bound>()
        val stored = rig.businessEntryRepo.findEntry(first.receipt.entryId).shouldNotBeNull()
        first.receipt shouldBe
            EntryReceipt(
                entryId = stored.entryId,
                entryRevision = 1L,
                installationId = stored.installationId,
                appKey = one.clientId,
                clientId = one.clientId,
                clientRevision = stored.clientRevision,
                approvalId = one.approval.approvalId,
                approvalRevision = one.approval.approvalRevision,
                providerBindingId = one.bindingId,
                providerBindingRevision = stored.providerBindingRevision,
                fixedTenantId = null,
            )

        refusal(inTx(writer, VerifiedEntryIntent.FirstUse(two.values(), ATTESTATION))) shouldBe (CONFLICT to "installation_not_pristine")
        val missingParent = VerifiedEntryIntent.Repair(two.values(), ATTESTATION, retainAppKey = UUID.randomUUID())
        refusal(inTx(writer, missingParent)) shouldBe (CONFLICT to "entry_parent_missing")
        rig.count("business_auth.client_entries") shouldBe 1

        // Control: a repair with history founds a fresh application for the second client; a retained key joins the first.
        val repaired = inTx(writer, VerifiedEntryIntent.Repair(two.values(), ATTESTATION)).shouldBeInstanceOf<EntryBindOutcome.Bound>()
        repaired.receipt.appKey shouldBe two.clientId
        rig.count("business_auth.applications") shouldBe 2
        rig.count("business_auth.client_entries", "status = 'ACTIVE'") shouldBe 2
    }

    @Test
    fun `a repair never binds a client that has an entry, live or ended, and writes nothing`() {
        val world = world()
        val one = world.pair("one")
        val writer = accepting.entryWriter.shouldNotBeNull()
        val first = bound(inTx(writer, VerifiedEntryIntent.FirstUse(one.values(), ATTESTATION)))
        val fresh = VerifiedEntryIntent.Repair(one.values(), ATTESTATION)
        val retained = VerifiedEntryIntent.Repair(one.values(), ATTESTATION, retainAppKey = first.appKey)

        listOf(fresh, retained).forEach { refusal(inTx(writer, it)) shouldBe (CONFLICT to NOT_FRESH) }
        rig.businessEntryRepo.endEntry(first.entryId, first.entryRevision).shouldNotBeNull()
        listOf(fresh, retained).forEach { refusal(inTx(writer, it)) shouldBe (CONFLICT to NOT_FRESH) }
        rig.count("business_auth.client_entries") shouldBe 1
        rig.count("business_auth.client_entries", "status = 'ACTIVE'") shouldBe 0
        rig.count("business_auth.applications") shouldBe 1

        // Control: a newly registered client binds into the retained application.
        val two = world.pair("two")
        val replaced = bound(inTx(writer, VerifiedEntryIntent.Repair(two.values(), ATTESTATION, retainAppKey = first.appKey)))
        (replaced.appKey to replaced.clientId) shouldBe (first.appKey to two.clientId)
        rig.count("business_auth.client_entries", "status = 'ACTIVE'") shouldBe 1
        rig.count("business_auth.applications") shouldBe 1
    }

    @Test
    fun `a repair never binds a client that holds an admission of any status, or whose key an application carries`() {
        val world = world()
        val writer = accepting.entryWriter.shouldNotBeNull()
        val first = bound(inTx(writer, VerifiedEntryIntent.FirstUse(world.pair("one").values(), ATTESTATION)))
        val admitted = world.pair("admitted")
        val admission =
            rig.business
                .createAdmission(world.operator, AdmissionCreateCmd(admitted.clientId, rig.biz.human(world.admin), AUDIENCE))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val repairs =
            listOf(first.appKey, null).map { VerifiedEntryIntent.Repair(admitted.values(), ATTESTATION, retainAppKey = it) }

        repairs.forEach { refusal(inTx(writer, it)) shouldBe (CONFLICT to NOT_FRESH) }
        rig.bed.migrator.update(
            "UPDATE business_auth.client_admissions SET status = 'REVOKED', revoked_at = now() WHERE id = ?",
            admission.id,
        ) shouldBe 1
        repairs.forEach { refusal(inTx(writer, it)) shouldBe (CONFLICT to NOT_FRESH) }

        // An application the client's own key names, with no entry of the client left to show it.
        val founder = world.pair("founder")
        rig.businessEntryRepo.insertApplication(first.installationId, founder.clientId)
        listOf(founder.clientId, first.appKey, null).forEach { key ->
            refusal(inTx(writer, VerifiedEntryIntent.Repair(founder.values(), ATTESTATION, retainAppKey = key))) shouldBe
                (CONFLICT to NOT_FRESH)
        }
        rig.count("business_auth.client_entries") shouldBe 1
        rig.count("business_auth.applications") shouldBe 2
    }

    @Test
    fun `a repair that retains the client's own application is refused when no such application exists`() {
        val world = world()
        val writer = accepting.entryWriter.shouldNotBeNull()
        inTx(writer, VerifiedEntryIntent.FirstUse(world.pair("one").values(), ATTESTATION)).shouldBeInstanceOf<EntryBindOutcome.Bound>()
        val two = world.pair("two")

        val retainsOwn = VerifiedEntryIntent.Repair(two.values(), ATTESTATION, retainAppKey = two.clientId)
        refusal(inTx(writer, retainsOwn)) shouldBe (CONFLICT to "entry_parent_missing")
        rig.count("business_auth.client_entries") shouldBe 1
        rig.count("business_auth.applications") shouldBe 1
    }

    @Test
    fun `a second client joins a retained application under its key and inherits no admission`() {
        val world = world()
        val one = world.pair("one")
        val two = world.pair("two")
        val writer = accepting.entryWriter.shouldNotBeNull()
        val first = bound(inTx(writer, VerifiedEntryIntent.FirstUse(one.values(), ATTESTATION)))
        // Client one holds an admission and its scope, so there is something client two could wrongly inherit.
        val admission =
            rig.business
                .createAdmission(world.operator, AdmissionCreateCmd(one.clientId, rig.biz.human(world.admin), AUDIENCE))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        rig.business
            .createTenantBinding(world.operator, TenantBindingCreateCmd(admission.id, "business"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        admissionsOf(one.clientId) shouldBe (1L to 1L)
        admissionsOf(two.clientId) shouldBe (0L to 0L)

        val joined = bound(inTx(writer, VerifiedEntryIntent.Repair(two.values(), ATTESTATION, retainAppKey = first.appKey)))
        joined.appKey shouldBe first.appKey
        joined.clientId shouldBe two.clientId
        rig.text("SELECT founding_client_id::text FROM business_auth.applications WHERE app_key = ?", first.appKey) shouldBe
            one.clientId.toString()
        rig.count("business_auth.applications") shouldBe 1
        // #1294 owns the allowance and setting rows of an application; the admission rows are the ones that exist here.
        admissionsOf(two.clientId) shouldBe (0L to 0L)
        admissionsOf(one.clientId) shouldBe (1L to 1L)
    }

    @Test
    fun `a repair whose bind the plan refuses leaves no new application and no entry`() {
        val world = world()
        val writer = accepting.entryWriter.shouldNotBeNull()
        inTx(writer, VerifiedEntryIntent.FirstUse(world.pair("one").values(), ATTESTATION)).shouldBeInstanceOf<EntryBindOutcome.Bound>()
        val two = world.pair("two")
        val stale = two.values().copy(expectedApprovalRevision = two.approval.approvalRevision + 1)

        refusal(inTx(writer, VerifiedEntryIntent.Repair(stale, ATTESTATION))) shouldBe (CONFLICT to "revision_mismatch")
        rig.count("business_auth.applications") shouldBe 1
        rig.count("business_auth.client_entries") shouldBe 1

        // Control: the current revision founds the application and binds.
        bound(inTx(writer, VerifiedEntryIntent.Repair(two.values(), ATTESTATION))).appKey shouldBe two.clientId
        rig.count("business_auth.applications") shouldBe 2
        rig.count("business_auth.client_entries") shouldBe 2
    }

    @Test
    fun `a bind the locked trust refuses answers the plan's refusal and writes nothing`() {
        val world = world()
        val one = world.pair("one")
        val writer = accepting.entryWriter.shouldNotBeNull()
        val stale = one.values().copy(expectedApprovalRevision = one.approval.approvalRevision + 1)

        inTx(writer, VerifiedEntryIntent.FirstUse(stale, ATTESTATION)).shouldBeInstanceOf<EntryBindOutcome.Refused>().reason shouldBe
            "revision_mismatch"
        rig.count("business_auth.client_entries") shouldBe 0
    }

    @Test
    fun `an unreachable primary answers unavailable from the writer and the closure reader`() {
        val one = world().pair("one")
        val broken = BusinessEntryRepository(JdbcTemplate(DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/none", "none", "none")))
        val plans =
            BusinessEntryPlans(
                rig.providerRepo,
                rig.entryRepo,
                rig.registryRepo,
                rig.bed.repositories.installation,
                broken,
                BusinessTrustedOrigins(),
                Instant::now,
            )
        val writer = JdbcEntryWriter(broken, plans, R5HostVerifier { true })

        val firstUse = VerifiedEntryIntent.FirstUse(one.values(), ATTESTATION)
        refusal(inTx(writer, firstUse)) shouldBe (UNAVAILABLE to JdbcEntryWriter.PRIMARY_UNAVAILABLE)
        JdbcEntryClosure(broken) { ByteArray(0) }.inspect(UUID.randomUUID(), 2L) shouldBe
            ClosureEvidence.Unavailable(JdbcEntryWriter.PRIMARY_UNAVAILABLE)
    }

    @Test
    fun `the closure reader proves nothing for a live, unknown, other-revision or unrecorded end`() {
        val world = world()
        val one = world.pair("one")
        val entry = rig.entries.bind(world.operator, one.clientId, one.approval, one.bindingId, AUDIENCE)
        val closure = accepting.entryClosure.shouldNotBeNull()

        closure.inspect(entry.entryId, entry.entryRevision) shouldBe ClosureEvidence.NotEnded(JdbcEntryClosure.NOT_ENDED)
        closure.inspect(UUID.randomUUID(), 2L) shouldBe ClosureEvidence.NotEnded(JdbcEntryClosure.NOT_ENDED)

        // An end with no recorded transition receipt, written below the command path, is never read as closure evidence.
        rig.businessEntryRepo.endEntry(entry.entryId, entry.entryRevision).shouldNotBeNull()
        closure.inspect(entry.entryId, entry.entryRevision) shouldBe ClosureEvidence.NotEnded(JdbcEntryClosure.NOT_ENDED)
        closure.inspect(entry.entryId, entry.entryRevision + 1) shouldBe ClosureEvidence.Unavailable("closure_unproven")
    }

    private fun inTx(
        writer: EntryWriter,
        intent: VerifiedEntryIntent,
    ): EntryBindOutcome = requireNotNull(tx.execute { writer.bind(intent) })

    private fun bound(outcome: EntryBindOutcome): EntryReceipt = outcome.shouldBeInstanceOf<EntryBindOutcome.Bound>().receipt

    /** The client's admission rows and the scope rows under them. */
    private fun admissionsOf(clientId: UUID): Pair<Long, Long> =
        rig.count("business_auth.client_admissions", "client_id = ?", clientId) to
            rig.count(
                "business_auth.admission_scopes",
                "admission_id IN (SELECT id FROM business_auth.client_admissions WHERE client_id = ?)",
                clientId,
            )

    private fun refusal(outcome: EntryBindOutcome): Pair<Int, String> =
        outcome.shouldBeInstanceOf<EntryBindOutcome.Refused>().let { it.status to it.reason }

    private fun world(): World {
        val admin = rig.biz.bootstrapAdmin()
        return World(admin, rig.callers.live(admin), rig.superAdmin())
    }

    private inner class World(
        val admin: UUID,
        val operator: BusinessBrowserPrincipal,
        val superAdmin: AuthenticatedPrincipal,
    ) {
        /** One browser client at its own origin, its provider binding and its approved exact pair, with no entry. */
        fun pair(code: String): Candidate {
            val origin = "https://$code.example.test"
            val client =
                rig.business
                    .createClient(
                        operator,
                        ClientCreateCmd(
                            code = "r5-$code",
                            displayName = "R5 $code",
                            kind = "browser",
                            browserOrigin = origin,
                            redirects = listOf("$origin/cb"),
                            audiences = listOf(AUDIENCE),
                        ),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                    .value.client
            val binding =
                rig.business
                    .createProviderBinding(operator, ProviderBindingCreateCmd(PROVIDER, client.id, AUDIENCE, code))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                    .value
            val approval = rig.entries.approve(superAdmin, PROVIDER, origin, "$origin/cb")
            return Candidate(client.id, client.revision, binding.id, approval)
        }
    }

    private data class Candidate(
        val clientId: UUID,
        val clientRevision: Long,
        val bindingId: UUID,
        val approval: EntryApprovalView,
    ) {
        fun values() =
            EntryBindValues(
                clientId = clientId,
                expectedClientRevision = clientRevision,
                approvalId = approval.approvalId,
                expectedApprovalRevision = approval.approvalRevision,
                providerBindingId = bindingId,
                audience = AUDIENCE,
                fixedTenantId = null,
                siblingEntryId = null,
                expectedSiblingRevision = null,
            )
    }

    private companion object {
        val PROVIDER: UUID = RegistryRig.SEEDED_PROVIDER
        const val AUDIENCE = "https://api.example.test/entry"
        const val FORBIDDEN = 403
        const val CONFLICT = 409
        const val UNAVAILABLE = 503
        const val NOT_FRESH = "repair_client_not_fresh"
        val ATTESTATION = R5HostAttestation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "graph-digest", "writer-probe")
    }
}
