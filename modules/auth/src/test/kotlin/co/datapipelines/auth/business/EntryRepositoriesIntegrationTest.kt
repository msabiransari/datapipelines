package co.datapipelines.auth.business

import co.datapipelines.auth.AuthEntryApprovalDraft
import co.datapipelines.auth.AuthEntryApprovalRow
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.SharedPostgres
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
import kotlin.random.Random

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
            TRUNCATE business_auth.command_receipts, public.write_transition_fences, public.write_transition_decisions,
                     public.write_transitions, public.write_fences, business_auth.client_entries,
                     business_auth.applications, public.auth_system_entries,
                     public.oauth_system_clients, public.auth_entry_approvals, business_auth.provider_bindings, business_auth.client_redirects,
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
        matched.providerMetadataExpired shouldBe false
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
        entries.findEndClosure(endKey(live.entryId)).shouldBeNull()
        entries.liveReturnsOfClient(client) shouldBe setOf("$ORIGIN/cb")
        entries.endEntry(fixed.entryId, expectedRevision = 1L).shouldNotBeNull()
        entries.liveReturnsOfClient(client).shouldBeEmpty()
    }

    @Test
    fun `a client is unused until an entry, an admission or an application names it, and stays used afterwards`() {
        val installation = entries.currentInstallationId().shouldNotBeNull()
        val fresh = browserClient("unused", ORIGIN)
        val approval = approvals.insertApproval(draft(ORIGIN, "$ORIGIN/cb"))
        entries.isClientUnused(fresh) shouldBe true

        val founder = browserClient("founder", ORIGIN)
        entries.insertApplication(installation, founder)
        entries.isClientUnused(founder) shouldBe false

        val joined = browserClient("joined", ORIGIN)
        val entry =
            entries.insertEntry(
                entryDraft(installation, joined, providerBinding(joined), approval, fixedTenant = null).copy(appKey = founder),
            )
        entries.isClientUnused(joined) shouldBe false
        entries.endEntry(entry.entryId, expectedRevision = 1L).shouldNotBeNull()
        entries.isClientUnused(joined) shouldBe false

        val admitted = browserClient("admitted", ORIGIN)
        admission(admitted)
        entries.isClientUnused(admitted) shouldBe false
        entries.isClientUnused(fresh) shouldBe true
    }

    @Test
    fun `an end reads back with its receipt count, its own transition and fence, and each part that differs`() {
        val key = endKey(UUID.randomUUID())
        val transition = endTransition(key)
        receipt(key, transition)

        val whole = entries.findEndClosure(key).shouldNotBeNull()
        whole.transitionId shouldBe transition
        (whole.receiptState to whole.transitionState) shouldBe ("APPLIED" to "completed")
        listOf(whole.receiptCount, whole.matchesEnd, whole.entryFenceClosed) shouldBe listOf(1L, true, true)
        whole.closedFenceEpochs shouldBe mapOf(key.fenceKey.joinToString("") { "%02x".format(it) } to 2L)
        whole.affectedDecisionIds.shouldBeEmpty()

        // Another revision, authority or fence under the same stored result is not this end.
        entries.findEndClosure(endKey(key, revision = 3L)).shouldNotBeNull().matchesEnd shouldBe false
        entries.findEndClosure(endKey(key, authorityId = "other")).shouldNotBeNull().matchesEnd shouldBe false
        entries.findEndClosure(endKey(key, fenceKey = ByteArray(DIGEST) { 9 })).shouldNotBeNull().entryFenceClosed shouldBe false

        schema.migrator.update("UPDATE public.write_fences SET epoch = 3 WHERE fence_key = ?", key.fenceKey)
        entries.findEndClosure(key).shouldNotBeNull().entryFenceClosed shouldBe false
        receipt(key, transition)
        entries.findEndClosure(key).shouldNotBeNull().receiptCount shouldBe 2L
    }

    private fun endKey(entryId: UUID) =
        BusinessEntryEndKey(
            commandKind = "client_entry.end",
            resultRef = "client_entry:$entryId:ENDED:2",
            resultRevision = 2L,
            authorityNamespace = "business",
            authorityKind = "binding",
            authorityId = entryId.toString(),
            fenceKey = digest(),
        )

    private fun endKey(
        key: BusinessEntryEndKey,
        revision: Long = key.resultRevision,
        authorityId: String = key.authorityId,
        fenceKey: ByteArray = key.fenceKey,
    ) = BusinessEntryEndKey(key.commandKind, key.resultRef, revision, key.authorityNamespace, key.authorityKind, authorityId, fenceKey)

    /** A completed end of [key] with its fence closed at epoch 2, written as the transition service leaves it. */
    private fun endTransition(key: BusinessEntryEndKey): UUID {
        val id = UUID.randomUUID()
        schema.migrator.update(
            """
            INSERT INTO public.write_transitions (transition_id, command_id, command_digest, caller_kind, caller_id, client_id,
                subject_id, action, namespace, scope, target_ref, target_pins_json, original_proof_digest, proof_kind, proof_digest,
                proof_expires_at, expected_revision, pending_revision, active_revision, state, completed_at,
                authority_namespace, authority_kind, authority_id)
            VALUES (?, ?, ?, 'human', 'admin', 'console', 'admin', 'authority.invalidate', 'business', 'business', ?,
                '{"v":"1","action":"authority.invalidate"}'::jsonb, ?, 'admin', ?, now() + interval '1 minute', 1, 2, 2, 'completed',
                clock_timestamp() + interval '1 second', ?, ?, ?)
            """,
            id,
            digest(),
            digest(),
            "registry:${key.commandKind}:$COMMAND",
            digest(),
            digest(),
            key.authorityNamespace,
            key.authorityKind,
            key.authorityId,
        )
        schema.migrator.update(
            "INSERT INTO public.write_fences (fence_key, epoch, closed, transition_id) VALUES (?, 2, TRUE, ?)",
            key.fenceKey,
            id,
        )
        schema.migrator.update(
            "INSERT INTO public.write_transition_fences (transition_id, fence_key, advanced_epoch) VALUES (?, ?, 2)",
            id,
            key.fenceKey,
        )
        return id
    }

    /** One applied receipt of [key]; the first carries the command the transition names, a second one another command. */
    private fun receipt(
        key: BusinessEntryEndKey,
        transition: UUID,
    ) {
        val taken = schema.migrator.queryForObject("SELECT count(*) FROM business_auth.command_receipts", Long::class.java) ?: 0L
        schema.migrator.update(
            """
            INSERT INTO business_auth.command_receipts (id, command_identity_key, caller_principal_id, scope, command_kind,
                request_digest, state, transition_id, result_ref, result_revision, correlation_id)
            VALUES (?, ?, ?, 'business', ?, ?, 'APPLIED', ?, ?, ?, ?)
            """,
            UUID.randomUUID(),
            if (taken == 0L) COMMAND else "b".repeat(COMMAND.length),
            UUID.randomUUID(),
            key.commandKind,
            COMMAND,
            transition,
            key.resultRef,
            key.resultRevision,
            UUID.randomUUID(),
        )
    }

    private fun digest(): ByteArray = Random.nextBytes(DIGEST)

    private fun admission(client: UUID) {
        val principal = UUID.randomUUID()
        schema.migrator.update(
            "INSERT INTO business_auth.principals (id, kind) VALUES (?, 'human')",
            principal,
        )
        schema.migrator.update(
            "INSERT INTO business_auth.client_admissions (id, client_id, principal_id, audience) VALUES (?, ?, ?, ?)",
            UUID.randomUUID(),
            client,
            principal,
            AUDIENCE,
        )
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
            systemClient(client)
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

    /** The registration a System entry has to name since V81, owned by a person of its own; it is stored once. */
    private fun systemClient(id: UUID) {
        val known = schema.migrator.queryForObject("SELECT count(*) FROM public.oauth_system_clients WHERE id = ?", Int::class.java, id)
        if (known == 1) return
        val owner = SharedPostgres.insertHumanUser(schema.migrator, email = "client-owner-$id@entry.example")
        schema.migrator.update(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                "owner_epoch) VALUES (?, 'serving_browser', 'browser', 'Synthetic', ?, ?, jsonb_build_array(CAST(? AS text)), ?, 1)",
            id,
            AUDIENCE,
            ORIGIN,
            "$ORIGIN/cb",
            owner,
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
        const val DIGEST = 32
        val COMMAND = "a".repeat(64)
        const val SIDE = AuthEntryApprovalRow.SIDE_BUSINESS
        const val ORIGIN = "https://one.example"
        const val OTHER = "https://two.example"
        const val AUDIENCE = "https://api.example/app"
    }
}
