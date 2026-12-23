package co.datapipelines.authorization

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * The #1338 entry models refuse every shape that would let an entry resolve on less than its exact pins: a browser
 * entry without its trusted origin, a native one with an origin, a non-positive pin, a provider binding pinned on the
 * System side, a resolved entry with no fence, and a System registration without a positive incarnation.
 */
class EntryRegistryModelsTest {
    @Test
    fun `entry kinds round trip their wire values and refuse an unknown one`() {
        for (kind in EntryKind.entries) {
            assertEquals(kind, EntryKind.fromWire(kind.wire))
            assertEquals(kind, EntryKind.fromWireOrNull(kind.wire))
        }
        assertNull(EntryKind.fromWireOrNull("service"))
        assertNull(EntryKind.fromWireOrNull(null))
        val refused = assertThrows(IllegalArgumentException::class.java) { EntryKind.fromWire("service") }
        assertEquals("Unsupported entry kind: service", refused.message)
    }

    @Test
    fun `a tenant constraint names its fixed tenant or none`() {
        val tenant = UUID.randomUUID()
        assertNull(EntryTenantConstraint.None.tenantId)
        assertEquals(tenant, EntryTenantConstraint.Fixed(tenant).tenantId)
    }

    @Test
    fun `a verified request pairs a browser with its trusted origin and a native app with none`() {
        val browser = request(EntryKind.BROWSER, ORIGIN)
        assertEquals(EntryTenantConstraint.None, browser.tenant)
        assertNull(request(EntryKind.NATIVE, null).trustedOrigin)

        assertRefused("A browser entry names its trusted origin; a native entry names none") { request(EntryKind.BROWSER, null) }
        assertRefused("A browser entry names its trusted origin; a native entry names none") { request(EntryKind.BROWSER, " ") }
        assertRefused("A browser entry names its trusted origin; a native entry names none") { request(EntryKind.NATIVE, ORIGIN) }
        assertRefused("audience and redirect must not be blank") { request(EntryKind.BROWSER, ORIGIN, audience = " ") }
        assertRefused("audience and redirect must not be blank") { request(EntryKind.BROWSER, ORIGIN, redirect = "") }
    }

    @Test
    fun `entry pins are positive and only a Business entry pins its provider binding`() {
        val business = businessPins()
        assertEquals(1L, business.providerBindingRevision)
        assertNull(systemPins().providerBindingId)

        assertRefused("Entry pins must be positive") { business.copy(entryRevision = 0L) }
        assertRefused("Entry pins must be positive") { business.copy(approvalRevision = 0L) }
        assertRefused("Entry pins must be positive") { business.copy(providerRevision = -1L) }
        assertRefused("Entry pins must be positive") { business.copy(clientRevision = 0L) }
        assertRefused("Entry pins must be positive") { business.copy(providerBindingRevision = 0L) }
        assertRefused("A provider binding pin names id and revision") { business.copy(providerBindingRevision = null) }
        assertRefused("Only a Business entry pins a provider binding") {
            systemPins().copy(providerBindingId = UUID.randomUUID(), providerBindingRevision = 1L)
        }
        assertRefused("Only a Business entry pins a provider binding") { business.copy(side = RegistrySide.SYSTEM) }
    }

    @Test
    fun `a resolved entry links fences and only a Business entry names its application`() {
        val app = UUID.randomUUID()
        val installation = UUID.randomUUID()
        val business = resolved(businessPins(), app, installation)
        assertEquals(app, business.appKey)
        assertNull(resolved(systemPins(), null, null).appKey)

        assertRefused("An entry links fences") { business.copy(fenceTargets = emptySet()) }
        assertRefused("Only a Business entry names an application") { resolved(businessPins(), null, installation) }
        assertRefused("Only a Business entry names an application") { resolved(businessPins(), app, null) }
        assertRefused("Only a Business entry names an application") { resolved(systemPins(), app, installation) }
    }

    @Test
    fun `entry resolutions carry their entry or their reason`() {
        val entry = resolved(systemPins(), null, null)
        assertEquals(entry, EntryResolution.Resolved(entry).entry)
        val denied = EntryResolution.Denied(BusinessError.DENIED, "entry_not_approved")
        assertEquals("entry_not_approved", denied.reason)
        assertEquals(BusinessError.DENIED, denied.error)
        assertEquals("primary_unavailable", EntryResolution.Unavailable("primary_unavailable").reason)
    }

    @Test
    fun `a System registration has a positive incarnation and a reader may find none`() {
        val client = UUID.randomUUID()
        val registration = SystemEntryClientRegistration(client, 1L, true, EntryKind.BROWSER, ORIGIN, setOf(REDIRECT), setOf(AUDIENCE))
        assertTrue(registration.active)
        assertRefused("incarnation must be positive") { registration.copy(incarnation = 0L) }

        val reader = SystemEntryClientReader { if (it == client) registration else null }
        assertEquals(registration, reader.registration(client))
        assertNull(reader.registration(UUID.randomUUID()))
        assertFalse(registration.copy(active = false).active)
    }

    private fun assertRefused(
        message: String,
        build: () -> Any,
    ) {
        val refused = assertThrows(IllegalArgumentException::class.java) { build() }
        assertEquals(message, refused.message)
    }

    private fun request(
        kind: EntryKind,
        origin: String?,
        audience: String = AUDIENCE,
        redirect: String = REDIRECT,
    ) = VerifiedEntryRequest(RegistrySide.BUSINESS, UUID.randomUUID(), UUID.randomUUID(), audience, kind, origin, redirect)

    private fun businessPins() =
        EntryPins(
            side = RegistrySide.BUSINESS,
            entryId = UUID.randomUUID(),
            entryRevision = 1L,
            approvalId = UUID.randomUUID(),
            approvalRevision = 1L,
            providerId = UUID.randomUUID(),
            providerRevision = 1L,
            clientId = UUID.randomUUID(),
            clientRevision = 1L,
            providerBindingId = UUID.randomUUID(),
            providerBindingRevision = 1L,
        )

    private fun systemPins() = businessPins().copy(side = RegistrySide.SYSTEM, providerBindingId = null, providerBindingRevision = null)

    private fun resolved(
        pins: EntryPins,
        appKey: UUID?,
        installationId: UUID?,
    ) = ResolvedEntry(
        pins = pins,
        kind = EntryKind.BROWSER,
        origin = ORIGIN,
        redirect = REDIRECT,
        audience = AUDIENCE,
        appKey = appKey,
        installationId = installationId,
        fixedTenantId = null,
        fenceTargets = setOf(WriteFenceTargets.entryApproval(pins.approvalId.toString())),
        evaluatedAt = Instant.EPOCH,
    )

    private companion object {
        const val ORIGIN = "https://app.example.test"
        const val REDIRECT = "https://app.example.test/cb"
        const val AUDIENCE = "https://api.example.test/entry"
    }
}
