package co.datapipelines.auth.business

import co.datapipelines.auth.AuthEntryApprovalDraft
import co.datapipelines.auth.AuthEntryApprovalRow
import co.datapipelines.auth.AuthEntryRepository
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The entry approval, System entry, application and client entry statements on PostgreSQL through the runtime login
 * (#1338, V79 and Business V4): every write returns its stored row, every read is the row the next statement sees.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryRepositoriesIntegrationTest {
    private val schema by lazy { BusinessAuthSchema.create("entry_repositories") }
    private val approvals by lazy { AuthEntryRepository(schema.runtime) }
    private val entries by lazy { BusinessEntryRepository(schema.runtime) }
    private val actor = UUID.randomUUID()

    @BeforeEach
    fun emptyTables() {
        schema.migrator.execute(
            """
            TRUNCATE business_auth.client_entries, business_auth.applications, public.auth_system_entries,
                     public.auth_entry_approvals, business_auth.provider_bindings, business_auth.client_redirects,
                     business_auth.client_audiences, business_auth.clients CASCADE;
            UPDATE business_auth.installation SET service_state = 'ENABLED';
            """,
        )
        schema.migrator.update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                "VALUES (?, ?, 'Entry actor', 'service', ?, TRUE, FALSE, 'service') ON CONFLICT (id) DO NOTHING",
            actor,
            "entry-actor-$actor@entry.invalid",
            "entry-actor-$actor",
        )
    }

    @Test
    fun `an approval is stored, found by id and by its exact pair, paged by id and withdrawn once`() {
        val first = approvals.insertApproval(draft(ORIGIN, "$ORIGIN/cb"))
        first.state shouldBe AuthEntryApprovalRow.STATE_ACTIVE
        first.isActive shouldBe true
        first.approvalRevision shouldBe 1L
        first.endedAt.shouldBeNull()
        val second = approvals.insertApproval(draft(OTHER, "$OTHER/cb"))
        val native = approvals.insertApproval(draft(null, "https://app.example/native", kind = "native"))

        approvals.findApproval(first.approvalId) shouldBe first
        approvals.findApproval(first.approvalId, forUpdate = true) shouldBe first
        approvals.findApprovalForShare(second.approvalId) shouldBe second
        approvals.findApproval(UUID.randomUUID()).shouldBeNull()
        approvals.findLiveApproval(SIDE, PROVIDER, 1L, "browser", ORIGIN, "$ORIGIN/cb") shouldBe first
        approvals.findLiveApproval(SIDE, PROVIDER, 1L, "native", null, "https://app.example/native") shouldBe native
        approvals.findLiveApproval(SIDE, PROVIDER, 1L, "browser", ORIGIN, "$OTHER/cb").shouldBeNull()

        // PostgreSQL orders uuid by unsigned bytes, the canonical text order; Java's UUID.compareTo is signed.
        val sorted = listOf(first, second, native).sortedBy { it.approvalId.toString() }
        approvals.pageApprovals(PROVIDER, null, 1) shouldContainExactly sorted.take(2)
        approvals.pageApprovals(PROVIDER, sorted[0].approvalId, 5) shouldContainExactly sorted.drop(1)

        approvals.withdrawApproval(first.approvalId, expectedRevision = 2L).shouldBeNull()
        val withdrawn = approvals.withdrawApproval(first.approvalId, expectedRevision = 1L).shouldNotBeNull()
        withdrawn.state shouldBe AuthEntryApprovalRow.STATE_WITHDRAWN
        withdrawn.isActive shouldBe false
        withdrawn.approvalRevision shouldBe 2L
        withdrawn.endedAt.shouldNotBeNull()
        approvals.withdrawApproval(first.approvalId, expectedRevision = 2L).shouldBeNull()
        approvals.findLiveApproval(SIDE, PROVIDER, 1L, "browser", ORIGIN, "$ORIGIN/cb").shouldBeNull()
    }

    @Test
    fun `provider clearance reads both sides and terminal approval rows still need settlement evidence`() {
        val system = approvals.insertApproval(draft(ORIGIN, "$ORIGIN/cb", side = AuthEntryApprovalRow.SIDE_SYSTEM))
        val business = approvals.insertApproval(draft(OTHER, "$OTHER/cb").copy(providerRevision = 2L))
        val withdrawn = approvals.withdrawApproval(system.approvalId, expectedRevision = 1L).shouldNotBeNull()

        approvals.providerApprovals(PROVIDER) shouldContainExactlyInAnyOrder listOf(withdrawn, business)
        approvals.providerApprovals(UUID.randomUUID()).shouldBeEmpty()
        approvals.hasSettledWithdrawal(
            withdrawn.approvalId,
            withdrawn.approvalRevision,
            "entry_approval:${withdrawn.approvalId}:WITHDRAWN:2",
            ByteArray(32),
        ) shouldBe false
    }

    @Test
    fun `a System entry is read joined with its approval and provider, live rows first and at most two`() {
        val approval = approvals.insertApproval(draft(ORIGIN, "$ORIGIN/cb", side = AuthEntryApprovalRow.SIDE_SYSTEM))
        val client = UUID.randomUUID()
        val entry = systemEntry(client, approval)
        systemEntry(client, approval, audience = "https://api.example/other")

        val matched = approvals.matchSystemEntries(client, PROVIDER, AUDIENCE, "browser", ORIGIN, "$ORIGIN/cb").single()
        matched.entryId shouldBe entry
        matched.entryStatus shouldBe "ACTIVE"
        matched.approvalState shouldBe AuthEntryApprovalRow.STATE_ACTIVE
        matched.approvalCurrentRevision shouldBe 1L
        matched.providerCurrentTrustRevision shouldBe 1L
        matched.providerActive shouldBe true
        matched.providerSystemEnabled shouldBe false
        approvals.findSystemEntry(entry).shouldNotBeNull().copy(evaluatedAt = matched.evaluatedAt) shouldBe matched
        approvals.findSystemEntry(UUID.randomUUID()).shouldBeNull()
        approvals.matchSystemEntries(client, PROVIDER, AUDIENCE, "browser", ORIGIN, "$OTHER/cb").shouldBeEmpty()

        approvals.withdrawApproval(approval.approvalId, 1L).shouldNotBeNull()
        val after = approvals.findSystemEntry(entry).shouldNotBeNull()
        after.approvalState shouldBe AuthEntryApprovalRow.STATE_WITHDRAWN
        after.approvalCurrentRevision shouldBe 2L
    }

    @Test
    fun `an application and its entries are stored, matched, paged with their effective state and ended once`() {
        val installation = entries.currentInstallationId().shouldNotBeNull()
        val client = browserClient("app-one", ORIGIN)
        val binding = providerBinding(client)
        val approval = approvals.insertApproval(draft(ORIGIN, "$ORIGIN/cb"))
        entries.isPristine(installation) shouldBe true
        entries.findApplicationForUpdate(installation, client).shouldBeNull()

        val app = entries.insertApplication(installation, client)
        app.appKey shouldBe client
        app.foundingClientId shouldBe client
        entries.findApplicationForUpdate(installation, client) shouldBe app
        val tenant = defaultTenant()
        val live = entries.insertEntry(entryDraft(installation, client, binding, approval, fixedTenant = null))
        val fixed = entries.insertEntry(entryDraft(installation, client, binding, approval, fixedTenant = tenant))
        live.isActive shouldBe true
        live.entryRevision shouldBe 1L
        entries.isPristine(installation) shouldBe false

        entries.findEntry(live.entryId) shouldBe live
        entries.findEntry(live.entryId, forUpdate = true) shouldBe live
        entries.findEntry(UUID.randomUUID()).shouldBeNull()
        // PostgreSQL orders uuid by unsigned bytes, the canonical text order; Java's UUID.compareTo is signed.
        val sorted = listOf(live, fixed).sortedBy { it.entryId.toString() }
        entries.liveEntriesOfClientForUpdate(client) shouldContainExactly sorted
        entries.registrationsOfApplication(installation, client) shouldContainExactly sorted

        val matched = entries.matchEntries(client, PROVIDER, AUDIENCE, "browser", ORIGIN, "$ORIGIN/cb", null).single()
        matched.entry shouldBe live
        matched.origin shouldBe ORIGIN
        matched.providerProtocol shouldBe "oidc"
        matched.providerMetadataExpired shouldBe false
        matched.clientActive shouldBe true
        matched.clientBrowserOrigin shouldBe ORIGIN
        matched.bindingActive shouldBe true
        matched.redirectActive shouldBe true
        matched.audienceActive shouldBe true
        matched.tenantActive.shouldBeNull()
        matched.serviceState shouldBe "ENABLED"
        matched.installationCurrent shouldBe true
        entries.matchEntries(client, PROVIDER, AUDIENCE, "browser", ORIGIN, "$ORIGIN/cb", tenant).single().tenantActive shouldBe true
        entries.findMatch(fixed.entryId).shouldNotBeNull().entry shouldBe fixed
        entries.findMatch(UUID.randomUUID()).shouldBeNull()

        entries.pageEntries(client, null, 1).map { it.second } shouldContainExactly listOf("ACTIVE", "ACTIVE")
        entries.pageEntries(client, sorted[0].entryId, 5).map { it.first } shouldContainExactly listOf(sorted[1])

        entries.endEntry(live.entryId, expectedRevision = 2L).shouldBeNull()
        val ended = entries.endEntry(live.entryId, expectedRevision = 1L).shouldNotBeNull()
        ended.isActive shouldBe false
        ended.entryRevision shouldBe 2L
        ended.endedAt.shouldNotBeNull()
        entries.liveEntriesOfClientForUpdate(client) shouldContainExactly listOf(fixed)
        entries.matchEntries(client, PROVIDER, AUDIENCE, "browser", ORIGIN, "$ORIGIN/cb", null).shouldBeEmpty()
        approvals.withdrawApproval(approval.approvalId, 1L).shouldNotBeNull()
        entries.pageEntries(client, null, 5).associate { it.first.entryId to it.second } shouldBe
            mapOf(live.entryId to "ENDED", fixed.entryId to "WITHDRAWN")
        entries.findEndClosure("client_entry:${live.entryId}:ENDED:2").shouldBeNull()
    }

    private fun draft(
        origin: String?,
        redirect: String,
        kind: String = "browser",
        side: String = SIDE,
    ) = AuthEntryApprovalDraft(UUID.randomUUID(), side, PROVIDER, 1L, kind, origin, redirect, actor)

    private fun systemEntry(
        client: UUID,
        approval: AuthEntryApprovalRow,
        audience: String = AUDIENCE,
    ): UUID =
        UUID.randomUUID().also { id ->
            schema.migrator.update(
                "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                    "approval_revision, provider_id, provider_revision, audience) VALUES (?, ?, 1, ?, ?, 1, ?, 1, ?)",
                id,
                client,
                approval.approvalId,
                approval.kind,
                PROVIDER,
                audience,
            )
        }

    private fun browserClient(
        code: String,
        origin: String,
    ): UUID =
        UUID.randomUUID().also { id ->
            schema.migrator.update(
                "INSERT INTO business_auth.clients (id, code, kind, display_name, pkce_method, browser_origin) " +
                    "VALUES (?, ?, 'browser', ?, 'S256', ?)",
                id,
                code,
                code,
                origin,
            )
            schema.migrator.update(
                "INSERT INTO business_auth.client_redirects (id, client_id, client_kind, exact_uri) VALUES (?, ?, 'browser', ?)",
                UUID.randomUUID(),
                id,
                "$origin/cb",
            )
            schema.migrator.update(
                "INSERT INTO business_auth.client_audiences (id, client_id, audience) VALUES (?, ?, ?)",
                UUID.randomUUID(),
                id,
                AUDIENCE,
            )
        }

    private fun providerBinding(client: UUID): UUID =
        UUID.randomUUID().also { id ->
            schema.migrator.update(
                "INSERT INTO business_auth.provider_bindings (id, provider_id, client_id, audience, label) VALUES (?, ?, ?, ?, 'SSO')",
                id,
                PROVIDER,
                client,
                AUDIENCE,
            )
        }

    private fun defaultTenant(): UUID =
        requireNotNull(
            schema.migrator.queryForObject("SELECT default_tenant_id FROM business_auth.installation", UUID::class.java),
        )

    @Suppress("LongParameterList")
    private fun entryDraft(
        installation: UUID,
        client: UUID,
        binding: UUID,
        approval: AuthEntryApprovalRow,
        fixedTenant: UUID?,
    ) = BusinessClientEntryDraft(
        entryId = UUID.randomUUID(),
        installationId = installation,
        appKey = client,
        clientId = client,
        clientKind = "browser",
        clientRevision = 1L,
        providerBindingId = binding,
        providerBindingRevision = 1L,
        approvalId = approval.approvalId,
        approvalRevision = approval.approvalRevision,
        providerId = PROVIDER,
        providerRevision = 1L,
        audience = AUDIENCE,
        fixedTenantId = fixedTenant,
    )

    private companion object {
        val PROVIDER: UUID = BusinessAuthSchema.PROVIDER
        const val SIDE = AuthEntryApprovalRow.SIDE_BUSINESS
        const val ORIGIN = "https://one.example"
        const val OTHER = "https://two.example"
        const val AUDIENCE = "https://api.example/app"
    }
}
