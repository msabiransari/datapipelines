package co.datapipelines.application.registry

import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.EntryTenantConstraint
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SystemEntryClientReader
import co.datapipelines.authorization.SystemEntryClientRegistration
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * #1338 System entries on PostgreSQL: a System entry resolves only on positive primary evidence of the exact client
 * registration it pins (#1239's reader), through a System-enabled provider whose trust revision has not moved, an
 * approval still live at its revision and a live entry. Without the reader nothing is queried and the answer is
 * Unavailable. A recheck answers the first pin that drifted. The System entry row is synthetic: #1333 owns its writer.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemEntryRegistryIntegrationTest {
    private val rig = RegistryRig()
    private var registration: SystemEntryClientRegistration? = null
    private val reader = SystemEntryClientReader { registration?.takeIf { r -> r.clientId == it } }
    private val registry = JdbcEntryRegistry(rig.entryRepo, rig.businessEntryRepo, reader)

    @BeforeEach
    fun reset() {
        rig.reset()
        registration = null
    }

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `an exact System entry resolves with its pins and fences and its recheck holds`() {
        val entry = entry()
        val resolved = registry.resolveEntry(entry.request()).shouldBeInstanceOf<EntryResolution.Resolved>().entry
        resolved.pins shouldBe entry.pins()
        resolved.appKey shouldBe null
        resolved.origin shouldBe ORIGIN
        resolved.fenceTargets shouldBe
            setOf(
                WriteFenceTargets.upstreamAuthority(WriteFenceTargets.SHARED_NAMESPACE, PROVIDER.toString()),
                WriteFenceTargets.entryApproval(entry.approval.approvalId.toString()),
                WriteFenceTargets.entryBinding(JdbcEntryRegistry.SYSTEM_NAMESPACE, entry.entryId.toString()),
            )
        registry
            .recheck(entry.pins())
            .shouldBeInstanceOf<EntryResolution.Resolved>()
            .entry.pins shouldBe entry.pins()
    }

    @Test
    fun `a System entry is unavailable without the registration reader and nothing resolves without the Business reader`() {
        val entry = entry()
        val readerless = JdbcEntryRegistry(rig.entryRepo, null)
        readerless.resolveEntry(entry.request()) shouldBe EntryResolution.Unavailable(JdbcEntryRegistry.SYSTEM_READER_MISSING)
        readerless.recheck(entry.pins()) shouldBe EntryResolution.Unavailable(JdbcEntryRegistry.SYSTEM_READER_MISSING)

        val business = entry.request().copy(side = RegistrySide.BUSINESS)
        reason(readerless.resolveEntry(business)) shouldBe JdbcEntryRegistry.BUSINESS_READER_MISSING
        val businessPins =
            entry.pins().copy(side = RegistrySide.BUSINESS, providerBindingId = UUID.randomUUID(), providerBindingRevision = 1L)
        reason(readerless.recheck(businessPins)) shouldBe JdbcEntryRegistry.BUSINESS_READER_MISSING
    }

    @Test
    fun `a request with an invalid origin or return, or a fixed tenant, is refused before any match`() {
        val entry = entry()
        reason(registry.resolveEntry(entry.request(origin = "https://app.example.test/path"))) shouldBe JdbcEntryRegistry.ORIGIN_INVALID
        reason(registry.resolveEntry(entry.request(origin = "https://*.example.test"))) shouldBe JdbcEntryRegistry.ORIGIN_INVALID
        reason(registry.resolveEntry(entry.request(redirect = "$ORIGIN/cb#fragment"))) shouldBe JdbcEntryRegistry.REDIRECT_INVALID
        val fixed = entry.request().copy(tenant = EntryTenantConstraint.Fixed(UUID.randomUUID()))
        reason(registry.resolveEntry(fixed)) shouldBe JdbcEntryRegistry.TENANT_NOT_ALLOWED
        reason(registry.resolveEntry(entry.request(redirect = "$ORIGIN/other"))) shouldBe JdbcEntryRegistry.ENTRY_NOT_APPROVED
    }

    @Test
    fun `the registration must be the live incarnation the entry pins, at the exact kind, origin, return and audience`() {
        val entry = entry()
        val live = requireNotNull(registration)
        val refusals =
            listOf(
                null to JdbcEntryRegistry.CLIENT_DISABLED,
                live.copy(active = false) to JdbcEntryRegistry.CLIENT_DISABLED,
                live.copy(incarnation = 2L) to JdbcEntryRegistry.REGISTRATION_REPLACED,
                live.copy(kind = EntryKind.NATIVE, origin = null) to JdbcEntryRegistry.ENTRY_NOT_APPROVED,
                live.copy(origin = "https://other.example.test") to JdbcEntryRegistry.ORIGIN_CHANGED,
                live.copy(redirects = setOf("$ORIGIN/other")) to JdbcEntryRegistry.REDIRECT_INACTIVE,
                live.copy(audiences = setOf("https://api.example.test/other")) to JdbcEntryRegistry.AUDIENCE_INACTIVE,
            )
        refusals.forEach { (current, expected) ->
            registration = current
            reason(registry.resolveEntry(entry.request())) shouldBe expected
            reason(registry.recheck(entry.pins())) shouldBe expected
        }
        registration = live
        registry.resolveEntry(entry.request()).shouldBeInstanceOf<EntryResolution.Resolved>()
    }

    @Test
    fun `a provider not enabled for System, a moved trust revision and a withdrawn approval never resolve`() {
        val entry = entry()
        rig.bed.migrator.update("UPDATE public.auth_providers SET system_enabled = false WHERE id = ?", PROVIDER)
        reason(registry.resolveEntry(entry.request())) shouldBe JdbcEntryRegistry.PROVIDER_INACTIVE

        rig.bed.migrator.update(
            "UPDATE public.auth_providers SET system_enabled = true, trust_revision = trust_revision + 1 WHERE id = ?",
            PROVIDER,
        )
        reason(registry.resolveEntry(entry.request())) shouldBe JdbcEntryRegistry.TRUST_SUPERSEDED

        rig.bed.migrator.update(
            "UPDATE public.auth_entry_approvals SET state = 'WITHDRAWN', approval_revision = 2, ended_at = now() WHERE approval_id = ?",
            entry.approval.approvalId,
        )
        reason(registry.resolveEntry(entry.request())) shouldBe JdbcEntryRegistry.APPROVAL_WITHDRAWN
        reason(registry.recheck(entry.pins())) shouldBe JdbcEntryRegistry.APPROVAL_WITHDRAWN
    }

    @Test
    fun `a System entry holds until its provider's metadata deadline and is refused after it`() {
        val entry = entry()

        fun deadline(offset: String) =
            rig.bed.migrator.update(
                "UPDATE public.auth_providers SET metadata_expires_at = clock_timestamp() + ?::interval WHERE id = ?",
                offset,
                PROVIDER,
            ) shouldBe 1

        deadline("1 hour")
        registry.resolveEntry(entry.request()).shouldBeInstanceOf<EntryResolution.Resolved>()
        registry.recheck(entry.pins()).shouldBeInstanceOf<EntryResolution.Resolved>()

        deadline("-1 second")
        reason(registry.resolveEntry(entry.request())) shouldBe JdbcEntryRegistry.PROVIDER_INELIGIBLE
        reason(registry.recheck(entry.pins())) shouldBe JdbcEntryRegistry.PROVIDER_INELIGIBLE

        // A refresh that moves the deadline on restores the same row; a provider with no deadline never expires.
        deadline("1 hour")
        registry.recheck(entry.pins()).shouldBeInstanceOf<EntryResolution.Resolved>()
        rig.bed.migrator.update("UPDATE public.auth_providers SET metadata_expires_at = NULL WHERE id = ?", PROVIDER) shouldBe 1
        registry.recheck(entry.pins()).shouldBeInstanceOf<EntryResolution.Resolved>()
    }

    @Test
    fun `a recheck answers an ended entry, an unknown entry and the first pin that drifted`() {
        val entry = entry()
        val pins = entry.pins()
        reason(registry.recheck(pins.copy(entryRevision = 2L))) shouldBe JdbcEntryRegistry.ENTRY_CHANGED
        reason(registry.recheck(pins.copy(approvalRevision = 2L))) shouldBe JdbcEntryRegistry.APPROVAL_WITHDRAWN
        reason(registry.recheck(pins.copy(providerRevision = 2L))) shouldBe JdbcEntryRegistry.TRUST_SUPERSEDED
        reason(registry.recheck(pins.copy(clientRevision = 2L))) shouldBe JdbcEntryRegistry.ENTRY_CHANGED
        reason(registry.recheck(pins.copy(entryId = UUID.randomUUID()))) shouldBe JdbcEntryRegistry.ENTRY_NOT_APPROVED

        rig.bed.migrator.update(
            "UPDATE public.auth_system_entries SET status = 'ENDED', entry_revision = 2, ended_at = now() WHERE entry_id = ?",
            entry.entryId,
        )
        reason(registry.recheck(pins)) shouldBe JdbcEntryRegistry.ENTRY_ENDED
        // An ended entry no longer matches a new request at all.
        reason(registry.resolveEntry(entry.request())) shouldBe JdbcEntryRegistry.ENTRY_NOT_APPROVED
    }

    @Test
    fun `an unreachable primary answers unavailable`() {
        val entry = entry()
        val broken = JdbcTemplate(DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/none", "none", "none"))
        val impaired = JdbcEntryRegistry(AuthEntryRepository(broken), null, reader)
        impaired.resolveEntry(entry.request()) shouldBe EntryResolution.Unavailable(JdbcEntryRegistry.PRIMARY_UNAVAILABLE)
        impaired.recheck(entry.pins()) shouldBe EntryResolution.Unavailable(JdbcEntryRegistry.PRIMARY_UNAVAILABLE)
    }

    private fun reason(resolution: EntryResolution): String = resolution.shouldBeInstanceOf<EntryResolution.Denied>().reason

    /** One System-enabled provider, one System approval of the exact pair, one live entry and its live registration. */
    private fun entry(): SystemEntry {
        val superAdmin = rig.superAdmin()
        rig.bed.migrator.update("UPDATE public.auth_providers SET system_enabled = true WHERE id = ?", PROVIDER)
        val approval = rig.entries.approve(superAdmin, PROVIDER, ORIGIN, REDIRECT, side = "system")
        val clientId = UUID.randomUUID()
        val entryId = UUID.randomUUID()
        rig.bed.migrator.update(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                "owner_epoch) VALUES (?, 'serving_browser', 'browser', 'Synthetic', ?, ?, jsonb_build_array(CAST(? AS text)), ?, 1) " +
                "ON CONFLICT (id) DO NOTHING",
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
            PROVIDER,
            approval.providerRevision,
            AUDIENCE,
        )
        registration = SystemEntryClientRegistration(clientId, 1L, true, EntryKind.BROWSER, ORIGIN, setOf(REDIRECT), setOf(AUDIENCE))
        return SystemEntry(entryId, clientId, approval)
    }

    private data class SystemEntry(
        val entryId: UUID,
        val clientId: UUID,
        val approval: EntryApprovalView,
    ) {
        fun request(
            origin: String = ORIGIN,
            redirect: String = REDIRECT,
        ) = VerifiedEntryRequest(RegistrySide.SYSTEM, clientId, PROVIDER, AUDIENCE, EntryKind.BROWSER, origin, redirect)

        fun pins() =
            EntryPins(
                side = RegistrySide.SYSTEM,
                entryId = entryId,
                entryRevision = 1L,
                approvalId = approval.approvalId,
                approvalRevision = approval.approvalRevision,
                providerId = PROVIDER,
                providerRevision = approval.providerRevision,
                clientId = clientId,
                clientRevision = 1L,
            )
    }

    private companion object {
        val PROVIDER: UUID = RegistryRig.SEEDED_PROVIDER
        const val ORIGIN = "https://app.example.test"
        const val REDIRECT = "https://app.example.test/cb"
        const val AUDIENCE = "https://api.example.test/entry"
    }
}
