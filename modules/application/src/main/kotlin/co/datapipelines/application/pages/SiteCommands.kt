package co.datapipelines.application.pages

import co.datapipelines.pages.AuthorityOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.OriginVerificationPort
import co.datapipelines.pages.OriginVerificationResult
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PolicyRequest
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.RefusingPolicyPort
import co.datapipelines.pages.SiteNames
import co.datapipelines.typesystem.DatapipelinesException
import java.sql.Connection
import java.util.UUID

/** A created site: disabled, at its first revision. */
data class SiteHead(
    val id: UUID,
    val workspaceId: UUID,
    val name: String,
    val revision: Long,
)

/**
 * Disabled-site creation and enablement precheck (A2; I:257, P5 P-8). Private to the authenticated orchestration
 * layer: P8's route admits a selected workspace administrator and maps the domain codes. Before operator enrollment
 * the command is refused with 409 page.enrollment_required. On an enrolled installation it is the workspace's first
 * witnessed write when the workspace has not joined, and it settles exactly one operation whose receipt carries the
 * site revision.
 */
class SiteCommands(
    private val writer: DesignWriter,
    private val writerInventory: PagesWriterInventory,
    private val policyPort: PolicyPort = RefusingPolicyPort(),
    private val originVerifier: OriginVerificationPort = DEFAULT_ORIGIN_VERIFIER,
) {
    @JvmOverloads
    fun createDisabled(
        workspaceId: UUID,
        name: String,
        authorize: () -> Unit = {},
    ): SiteHead {
        if (!SiteNames.valid(name)) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Site names are lowercase slugs of 1 to 63 characters")
        }
        authorize()
        val id = UUID.randomUUID()
        val revision =
            writer.site(workspaceId, { db ->
                authorize()
                requireFree(db, workspaceId, name)
            }) { db ->
                authorize()
                requireFree(db, workspaceId, name)
                insert(db, id, workspaceId, name)
            }
        return SiteHead(id, workspaceId, name, revision)
    }

    /**
     * Application site-enablement precheck (I:257, P5 P-8): verifies the live writer-adapter inventory and
     * [policyPort] before any `sites.enabled` write. On normal boot [RefusingPolicyPort] keeps public site
     * activation closed; isolated tests supply an eligible policy port.
     */
    fun enableSite(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        authorize: () -> Unit = {},
    ): Long {
        authorize()
        writerInventory.verifyAllRequired()
        val decision =
            policyPort.check(
                PolicyRequest(
                    workspaceId = workspaceId.toString(),
                    scope = siteId.toString(),
                    operation = AuthorityOperation.ACTIVATE,
                    channel = PagesChannel.REST,
                    purpose = ReadPurpose.SITE_READ,
                    resource = DesignPin("site", siteId.toString(), 1, released = true, digest = ""),
                    policyPins = emptyList(),
                ),
            )
        when (decision) {
            PolicyDecision.Approved -> {}

            is PolicyDecision.Unresolved -> {
                throw DatapipelinesException(
                    PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                    "Site activation policy unresolved: ${decision.requirement}",
                )
            }

            PolicyDecision.ProviderUnavailable -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Policy provider unavailable")
            }
        }
        return setSiteEnabled(workspaceId, siteId, expectedRevision, enabled = true, authorize = authorize)
    }

    /** Disables a site under expected site revision, preserving selections and revocations. */
    fun disableSite(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        authorize: () -> Unit = {},
    ): Long = setSiteEnabled(workspaceId, siteId, expectedRevision, enabled = false, authorize = authorize)

    private fun setSiteEnabled(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        enabled: Boolean,
        authorize: () -> Unit,
    ): Long =
        writer.site(
            workspaceId,
            { db ->
                authorize()
                requireSiteRevision(db, workspaceId, siteId, expectedRevision)
                if (enabled) verifySiteOrigins(db, workspaceId, siteId)
            },
        ) { db ->
            authorize()
            val current = requireSiteRevision(db, workspaceId, siteId, expectedRevision)
            if (current.second == enabled) {
                current.first
            } else {
                if (enabled) verifySiteOrigins(db, workspaceId, siteId)
                val nextRev = expectedRevision + 1L
                db.prepareStatement("UPDATE sites SET enabled = ?, revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
                    var i = 1
                    st.setBoolean(i++, enabled)
                    st.setLong(i++, nextRev)
                    st.setObject(i++, workspaceId)
                    st.setObject(i, siteId)
                    check(st.executeUpdate() == 1)
                }
                nextRev
            }
        }

    private fun verifySiteOrigins(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ) {
        val authorities =
            db
                .prepareStatement(
                    "SELECT authority FROM site_origins WHERE workspace_id = ? AND site_id = ? ORDER BY authority",
                ).use { st ->
                    st.setObject(1, workspaceId)
                    st.setObject(2, siteId)
                    st.executeQuery().use { rs ->
                        buildSet {
                            while (rs.next()) add(rs.getString(1))
                        }
                    }
                }
        when (val check = originVerifier.verifyForEnable(workspaceId, siteId, authorities)) {
            OriginVerificationResult.Verified -> {}

            is OriginVerificationResult.Unverified -> {
                throw DatapipelinesException(
                    PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                    "Site origin verification required before enablement: ${check.reason}",
                )
            }

            OriginVerificationResult.Unavailable -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Origin verification unavailable")
            }
        }
    }

    private fun requireSiteRevision(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
    ): Pair<Long, Boolean> =
        db.prepareStatement("SELECT revision, enabled FROM sites WHERE workspace_id = ? AND id = ? FOR UPDATE").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                val rev = rs.getLong("revision")
                if (rev != expectedRevision) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
                rev to rs.getBoolean("enabled")
            }
        }

    private fun requireFree(
        db: Connection,
        workspaceId: UUID,
        name: String,
    ) {
        val taken =
            db.prepareStatement("SELECT 1 FROM sites WHERE workspace_id = ? AND name = ?").use { statement ->
                statement.setObject(1, workspaceId)
                statement.setString(2, name)
                statement.executeQuery().use { it.next() }
            }
        if (taken) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "A site with this name exists")
    }

    private fun insert(
        db: Connection,
        id: UUID,
        workspaceId: UUID,
        name: String,
    ): Long {
        val sql =
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, ?, false, $FIRST_REVISION, '{}'::jsonb, '{}'::jsonb)"
        db.prepareStatement(sql).use { statement ->
            listOf(id, workspaceId, name).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            check(statement.executeUpdate() == 1)
        }
        return FIRST_REVISION
    }

    private companion object {
        const val FIRST_REVISION: Long = 1
        val DEFAULT_ORIGIN_VERIFIER =
            OriginVerificationPort { _, _, authorities ->
                if (authorities.isEmpty()) {
                    OriginVerificationResult.Verified
                } else {
                    OriginVerificationResult.Unverified("origin verification is not configured")
                }
            }
    }
}
