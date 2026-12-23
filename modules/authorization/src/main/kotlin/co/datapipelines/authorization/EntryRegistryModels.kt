package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/** How an application enters (#1338): a browser at one exact origin, or a native app at one exact app-claimed return. */
enum class EntryKind(
    val wire: String,
) {
    BROWSER("browser"),
    NATIVE("native"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(EntryKind::wire)

        fun fromWireOrNull(value: String?): EntryKind? = value?.let(BY_WIRE::get)

        fun fromWire(value: String): EntryKind = requireNotNull(BY_WIRE[value]) { "Unsupported entry kind: $value" }
    }
}

/** The tenant constraint an entry request asks for (#1338). */
sealed interface EntryTenantConstraint {
    /** The fixed tenant, or null for a chooser or administrative entry. */
    val tenantId: UUID?

    /** A chooser or administrative entry: the entry fixes no tenant. */
    data object None : EntryTenantConstraint {
        override val tenantId: UUID? get() = null
    }

    /** An entry fixed to exactly one tenant. */
    data class Fixed(
        override val tenantId: UUID,
    ) : EntryTenantConstraint
}

/**
 * One interactive entry as the authentication layer verified it (#1338, implementation §2.4).
 *
 * [trustedOrigin] is the browser origin of the registered transaction, taken from the trusted deployment configuration;
 * never a raw `Host`, a forwarded header, a posted app key or the shared consent host. A native request carries none:
 * no Origin is synthesized and no cookie is transferred.
 */
data class VerifiedEntryRequest(
    val side: RegistrySide,
    val clientId: UUID,
    val providerId: UUID,
    val audience: String,
    val kind: EntryKind,
    val trustedOrigin: String?,
    val redirect: String,
    val tenant: EntryTenantConstraint = EntryTenantConstraint.None,
) {
    init {
        require(audience.isNotBlank() && redirect.isNotBlank()) { "audience and redirect must not be blank" }
        require((kind == EntryKind.BROWSER) == !trustedOrigin.isNullOrBlank()) {
            "A browser entry names its trusted origin; a native entry names none"
        }
    }
}

/** The immutable pins of one resolved entry, rechecked on primary before every later effect (#1338 for #1239, #1294). */
data class EntryPins(
    val side: RegistrySide,
    val entryId: UUID,
    val entryRevision: Long,
    val approvalId: UUID,
    val approvalRevision: Long,
    val providerId: UUID,
    val providerRevision: Long,
    val clientId: UUID,
    val clientRevision: Long,
    val providerBindingId: UUID? = null,
    val providerBindingRevision: Long? = null,
) {
    init {
        require(listOf(entryRevision, approvalRevision, providerRevision, clientRevision).all { it >= 1L }) {
            "Entry pins must be positive"
        }
        require((providerBindingId == null) == (providerBindingRevision == null)) { "A provider binding pin names id and revision" }
        require(providerBindingRevision == null || providerBindingRevision >= 1L) { "Entry pins must be positive" }
        require((side == RegistrySide.BUSINESS) == (providerBindingId != null)) { "Only a Business entry pins a provider binding" }
    }
}

/** Exactly one live entry tuple, with the fences every admission through it links (#1338 §A.2). */
data class ResolvedEntry(
    val pins: EntryPins,
    val kind: EntryKind,
    val origin: String?,
    val redirect: String,
    val audience: String,
    val appKey: UUID?,
    val installationId: UUID?,
    val fixedTenantId: UUID?,
    val fenceTargets: Set<FenceTarget>,
    val evaluatedAt: Instant,
) {
    init {
        require(fenceTargets.isNotEmpty()) { "An entry links fences" }
        require((pins.side == RegistrySide.BUSINESS) == (appKey != null && installationId != null)) {
            "Only a Business entry names an application"
        }
    }
}

/** Typed outcome of [EntryRegistry]; unknown, ambiguous, withdrawn, stale and impaired entries never resolve. */
sealed interface EntryResolution {
    data class Resolved(
        val entry: ResolvedEntry,
    ) : EntryResolution

    data class Denied(
        val error: BusinessError,
        val reason: String,
    ) : EntryResolution

    data class Unavailable(
        val reason: String,
    ) : EntryResolution
}

/**
 * The positive evidence of one System OAuth client registration on primary (#1338 for #1239): the security-relevant
 * incarnation an entry pins, and the exact fields an entry is checked against at use. A management-only revision of the
 * registration is not part of it, so it cannot invalidate unrelated surviving authority.
 */
data class SystemEntryClientRegistration(
    val clientId: UUID,
    val incarnation: Long,
    val active: Boolean,
    val kind: EntryKind,
    val origin: String?,
    val redirects: Set<String>,
    val audiences: Set<String>,
) {
    init {
        require(incarnation >= 1L) { "incarnation must be positive" }
    }
}

/**
 * #1239's reader of System OAuth client registrations. Production installs none before #1239, and the entry registry then
 * answers every System entry request `Unavailable` without querying any client table.
 */
fun interface SystemEntryClientReader {
    fun registration(clientId: UUID): SystemEntryClientRegistration?
}
