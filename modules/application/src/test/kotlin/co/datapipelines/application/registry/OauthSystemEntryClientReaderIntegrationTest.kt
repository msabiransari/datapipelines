package co.datapipelines.application.registry

import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.VerifiedEntryRequest
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1239 — the real System client reader over real V81 rows, through the [EntryRegistryRuntime] production registers.
 *
 * O-1239-1: an entry approved for one registration never comes back after the client's origin or return changed, even
 * when the old value is restored; a management-only change leaves it usable. O-1239-2: an expired provider never resolves
 * a System entry. The registration edits are written directly: #1333 owns the command, and advances the incarnation.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OauthSystemEntryClientReaderIntegrationTest {
    private val rig = RegistryRig()
    private val clients = OauthSystemClientRepository(rig.jdbc)
    private val reader = OauthSystemEntryClientReader(clients)
    private val registry: EntryRegistry = EntryRegistryRuntime.create(rig.entryRepo, null, clients).entryRegistry

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `the reader returns the live registration and nothing for a client that can have no entry`() {
        val entry = entry()
        val live = requireNotNull(reader.registration(entry.clientId))
        live.incarnation shouldBe 1L
        live.active shouldBe true
        live.kind shouldBe EntryKind.BROWSER
        live.origin shouldBe ORIGIN
        live.redirects shouldBe setOf(REDIRECT)
        live.audiences shouldBe setOf(AUDIENCE)

        update(entry, "state = 'DISABLED'")
        requireNotNull(reader.registration(entry.clientId)).active shouldBe false
        update(entry, "kind = 'confidential', profile = 'serving_service', origin = NULL, redirects_json = '[]'::jsonb")
        reader.registration(entry.clientId) shouldBe null
        reader.registration(UUID.randomUUID()) shouldBe null
    }

    @Test
    fun `an entry never comes back after its client's origin moved away and returned`() {
        val entry = entry()
        entry.assertResolves()

        update(entry, "origin = 'https://moved.example.test', incarnation = incarnation + 1, revision = revision + 1")
        entry.assertRefused(JdbcEntryRegistry.REGISTRATION_REPLACED)

        update(entry, "origin = '$ORIGIN', incarnation = incarnation + 1, revision = revision + 1")
        requireNotNull(reader.registration(entry.clientId)).origin shouldBe ORIGIN
        entry.assertRefused(JdbcEntryRegistry.REGISTRATION_REPLACED)

        rig.bed.migrator.update(
            "UPDATE public.auth_system_entries SET status = 'ENDED', entry_revision = 2, ended_at = now() WHERE entry_id = ?",
            entry.entryId,
        ) shouldBe 1
        reason(registry.recheck(entry.pins)) shouldBe JdbcEntryRegistry.ENTRY_ENDED
        reason(registry.resolveEntry(entry.request)) shouldBe JdbcEntryRegistry.ENTRY_NOT_APPROVED
    }

    @Test
    fun `an entry never comes back after its client's return moved away and returned`() {
        val entry = entry()
        update(entry, "redirects_json = '[\"$ORIGIN/other\"]'::jsonb, incarnation = incarnation + 1, revision = revision + 1")
        entry.assertRefused(JdbcEntryRegistry.REGISTRATION_REPLACED)
        update(entry, "redirects_json = '[\"$REDIRECT\"]'::jsonb, incarnation = incarnation + 1, revision = revision + 1")
        entry.assertRefused(JdbcEntryRegistry.REGISTRATION_REPLACED)
    }

    @Test
    fun `a label change moves the management revision only and leaves the entry usable`() {
        val entry = entry()
        update(entry, "label = 'Renamed', revision = revision + 1")
        requireNotNull(clients.find(entry.clientId)).let {
            it.label shouldBe "Renamed"
            it.revision shouldBe 2L
            it.incarnation shouldBe 1L
        }
        entry.assertResolves()
    }

    @Test
    fun `an entry holds until its provider's metadata deadline and is refused after it`() {
        val entry = entry()
        deadline("1 hour")
        entry.assertResolves()
        deadline("-1 second")
        entry.assertRefused(JdbcEntryRegistry.PROVIDER_INELIGIBLE)
        deadline("1 hour")
        entry.assertResolves()
    }

    private fun deadline(offset: String) {
        rig.bed.migrator.update(
            "UPDATE public.auth_providers SET metadata_expires_at = clock_timestamp() + ?::interval WHERE id = ?",
            offset,
            RegistryRig.SEEDED_PROVIDER,
        ) shouldBe 1
    }

    private fun update(
        entry: LiveEntry,
        assignments: String,
    ) {
        rig.bed.migrator.update("UPDATE public.oauth_system_clients SET $assignments WHERE id = ?", entry.clientId) shouldBe 1
    }

    private fun reason(resolution: EntryResolution): String = resolution.shouldBeInstanceOf<EntryResolution.Denied>().reason

    private fun LiveEntry.assertResolves() {
        registry
            .resolveEntry(request)
            .shouldBeInstanceOf<EntryResolution.Resolved>()
            .entry.pins shouldBe pins
        registry
            .recheck(pins)
            .shouldBeInstanceOf<EntryResolution.Resolved>()
            .entry.pins shouldBe pins
    }

    private fun LiveEntry.assertRefused(expected: String) {
        reason(registry.resolveEntry(request)) shouldBe expected
        reason(registry.recheck(pins)) shouldBe expected
    }

    private fun entry(): LiveEntry {
        val superAdmin = rig.superAdmin()
        val provider = RegistryRig.SEEDED_PROVIDER
        rig.bed.migrator.update("UPDATE public.auth_providers SET system_enabled = true WHERE id = ?", provider)
        val approval = rig.entries.approve(superAdmin, provider, ORIGIN, REDIRECT, side = "system")
        val clientId = UUID.randomUUID()
        val entryId = UUID.randomUUID()
        rig.bed.migrator.update(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                "owner_epoch) VALUES (?, 'serving_browser', 'browser', 'Synthetic', ?, ?, jsonb_build_array(CAST(? AS text)), ?, 1)",
            clientId,
            AUDIENCE,
            ORIGIN,
            REDIRECT,
            superAdmin.userId,
        )
        rig.bed.migrator.update(
            "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                "approval_revision, provider_id, provider_revision, audience) VALUES (?, ?, 1, ?, 'browser', ?, ?, ?, ?)",
            entryId,
            clientId,
            approval.approvalId,
            approval.approvalRevision,
            provider,
            approval.providerRevision,
            AUDIENCE,
        )
        val request = VerifiedEntryRequest(RegistrySide.SYSTEM, clientId, provider, AUDIENCE, EntryKind.BROWSER, ORIGIN, REDIRECT)
        val pins =
            EntryPins(
                side = RegistrySide.SYSTEM,
                entryId = entryId,
                entryRevision = 1L,
                approvalId = approval.approvalId,
                approvalRevision = approval.approvalRevision,
                providerId = provider,
                providerRevision = approval.providerRevision,
                clientId = clientId,
                clientRevision = 1L,
            )
        return LiveEntry(entryId, clientId, request, pins)
    }

    private data class LiveEntry(
        val entryId: UUID,
        val clientId: UUID,
        val request: VerifiedEntryRequest,
        val pins: EntryPins,
    )

    private companion object {
        const val ORIGIN = "https://reader.example.test"
        const val REDIRECT = "https://reader.example.test/cb"
        const val AUDIENCE = "https://api.example.test/reader"
    }
}
