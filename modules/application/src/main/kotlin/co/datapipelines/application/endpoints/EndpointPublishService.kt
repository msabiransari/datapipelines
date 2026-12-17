package co.datapipelines.application.endpoints

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import org.springframework.transaction.support.TransactionOperations

/**
 * Creating, listing and deleting API entities (published-endpoints design §4.2, §6; dependency-graph record §24, #786) —
 * the one validated path the REST surface and the MCP tool share.
 *
 * ## Creation saves a DRAFT (R4, owner ruling 4 of 2026-11-08)
 *
 * [create] writes the entity AND its version 1 — a DRAFT pinned to the EXACT pipeline version the caller names — in one
 * transaction under the G0 protocol: the workspace guard, the pin's checks under it, then the registry key (path
 * absence matters) and the inserts. Creation is an authoring operation: a deployment with authoring disabled refuses it
 * (`endpoint.authoring_disabled`). In an authoring-enabled deployment that draft is the entity's current version and
 * serves under the normal runtime checks; the pin never moves when the pipeline's current version moves. Releasing it
 * is the release coordinator's (`POST /api/v1/endpoints/{id}/release`), never a creation shortcut.
 *
 * ## Pipelines are named, not id'd
 *
 * A version names its pipeline the way everything portable does (pipeline-contract §11.1): the NAME and the exact
 * version number, so the same body means the same thing on every deployment (record §5.3, A44).
 *
 * ## Order of checks
 *
 * Capability, grammar, then the pin (existence, exact version, eligibility, read-only, path variables — the shared
 * [EndpointPinValidator]), then the clamp, then the conflict: cheapest and most specific first.
 */
@Suppress("LongParameterList") // one collaborator per concern of the one creation path
class EndpointPublishService(
    private val endpoints: PublishedEndpointRepository,
    private val versions: PublishedEndpointVersionRepository,
    private val pins: EndpointPinValidator,
    registry: EndpointRegistry,
    private val audit: AuditEventSink,
    private val timeouts: TimeoutBounds,
    private val authoring: AuthoringGuard,
    /**
     * 178 — the promoter lens on the reads (auth.md §7.6 puts `endpoints_list/get` and `GET /api/v1/endpoints` in the
     * promoter's `lens` cell): since promotion-tree-walk R2a at level 2 an API is visible iff the lens's API arm admits
     * its route key — the APIs that are promotion rows, whatever their pins. Null keeps the unlensed behaviour.
     */
    private val lens: PromoterLens? = null,
    /**
     * #841 (G0) — the metadata transaction creation and deletion run in (joining the caller's when there is one). Null
     * runs the block bare — the directly constructed unit-test shape, with [writeGuard] at [MetadataWriterGuard.NONE].
     */
    transactions: TransactionOperations? = null,
    /** #841 — the writer guard; an exhausted wait refuses `endpoint.write.busy` (409) with nothing written. */
    writeGuard: MetadataWriterGuard = MetadataWriterGuard.NONE,
    private val stagedReservation: StagedVersionReservation = StagedVersionReservation.NONE,
) {
    private val writes = EndpointWrites(endpoints, versions, registry, transactions, writeGuard)

    /** The §5.5 clamp, passed in so `modules/application` reads no configuration itself. */
    data class TimeoutBounds(
        val defaultSeconds: Int,
        val minSeconds: Int,
        val maxSeconds: Int,
    ) {
        fun clamp(requested: Int?): Int = (requested ?: defaultSeconds).coerceIn(minSeconds, maxSeconds)
    }

    /**
     * Creates the API route [method] `pathPattern` with its version 1 DRAFT pinned to [pipelineName] at exactly
     * [pipelineVersion] (R3: the pinned version must be eligible under this deployment's posture —
     * `endpoint.pipeline_version.not_eligible`). The method is half of the route's identity (#1037), as immutable as
     * the path, and defaults to GET — the route every pre-#1037 surface already addresses.
     */
    @Suppress("LongParameterList") // the authored creation inputs, each its own field of the request
    fun create(
        principal: AuthenticatedPrincipal,
        pathPattern: String,
        pipelineName: String,
        pipelineVersion: Int,
        timeoutSeconds: Int?,
        description: String,
        method: EndpointMethod = EndpointMethod.GET,
    ): PublishedEndpoint {
        EndpointWrites.requireAuthoring(authoring)
        val workspaceId = principal.requireWorkspace().id
        val parsed = EndpointWrites.parsePath(pathPattern)
        val body = EndpointWrites.bodyOf(pipelineName, pipelineVersion, timeouts.clamp(timeoutSeconds), description)
        val endpoint =
            writes.inTransaction {
                // #841: workspace guard → the pin's checks under it → registry key → overlap check + inserts.
                writes.writeGuard.workspaces(listOf(workspaceId), PipelineErrorCodes.Endpoint.WRITE_BUSY)
                stagedReservation.requireRouteNotStagedConflict(workspaceId, parsed.pattern, method.name, allowExactSameRoute = false)
                val resolved = pins.check(workspaceId, parsed, body, EndpointPinValidator.Admission.ELIGIBLE, method)
                writes.createWithFirstVersion(
                    workspaceId,
                    parsed,
                    method,
                    resolved.record.id,
                    body,
                    PipelineVersionStatus.DRAFT,
                    principal.userId,
                )
            }
        audit.log(
            event = AUDIT_DRAFT_SAVED,
            userId = principal.userId,
            keyId = principal.keyId,
            details =
                mapOf(
                    "endpoint_id" to endpoint.id.toString(),
                    "path_pattern" to endpoint.pathPattern,
                    "method" to method.name,
                    "version" to EndpointWrites.FIRST_VERSION,
                    "pipeline" to body.pipelineName,
                    "pipeline_version" to body.pipelineVersion,
                    "timeout_seconds" to body.timeoutSeconds,
                    "created" to true,
                ),
        )
        return endpoint
    }

    /**
     * Deletes the API at a path and method, every version with it — the guarded entity deletion (#786 R1, versioning
     * §3.2): an API is deleted only while every version it holds is a DRAFT; any other version (a RELEASED one,
     * current or not, or a DISCARDED one) refuses `endpoint.version.last_release` (409) and nothing is deleted — the
     * parameter-set entity purge's rule. The check reads the versions under the entity row lock, inside the
     * transaction that deletes, after the workspace guard and the registry key, so no release can land between the
     * check and the delete.
     *
     * Path-addressed reads resolve GET when no method is supplied — the pre-#1037 contract of every caller. Returns
     * false when nothing exists there. Reads the ROW (valid or legacy): a legacy row is never served, and deleting it
     * IS the fix for it (#274), so a legacy row stays deletable whatever its converted version's status.
     */
    fun unpublish(
        principal: AuthenticatedPrincipal,
        pathPattern: String,
        method: EndpointMethod = EndpointMethod.GET,
    ): Boolean {
        val workspaceId = principal.requireWorkspace().id
        // Normalised like a creation (R-EP5): the stored form never carries the `/api` prefix.
        val stored = EndpointPath.normalize(pathPattern)
        val existing = endpoints.findRowByPath(stored, method) ?: return false
        // Another workspace's API is invisible rather than forbidden — the not-found discipline of every scoped read.
        if (existing.workspaceId != workspaceId && !principal.isSuperAdmin) return false

        // #841: the delete changes path absence, so it takes the row's workspace guard and the registry key; the row is
        // re-read under them, so a concurrent delete/re-create is judged on what is stored.
        val removed =
            writes.inTransaction {
                writes.writeGuard.workspaces(listOf(existing.workspaceId), PipelineErrorCodes.Endpoint.WRITE_BUSY)
                writes.writeGuard.endpointRegistry(PipelineErrorCodes.Endpoint.WRITE_BUSY)
                val row = endpoints.findRowByPath(stored, method)?.takeIf { it.id == existing.id }
                if (row is EndpointRow.Valid) refuseUnlessDraftOnly(row.endpoint)
                val deleted = row?.let { endpoints.deleteByPath(stored, method) } ?: false
                if (deleted) writes.invalidateAfterCommit()
                deleted
            }
        if (removed) {
            audit.log(
                event = AUDIT_UNPUBLISHED,
                userId = principal.userId,
                keyId = principal.keyId,
                details = mapOf("endpoint_id" to existing.id.toString(), "path_pattern" to stored, "method" to method.name),
            )
        }
        return removed
    }

    /**
     * #786 R1 — the native entity purge rule under the entity row lock (G0's third step; every version writer, release
     * included, takes it): every stored version, current or not, must be a DRAFT. The refusal names this API's own
     * blocking version — the caller already addressed this API in its own workspace — and nothing else.
     */
    private fun refuseUnlessDraftOnly(endpoint: PublishedEndpoint) {
        versions.lockEntity(endpoint.id) ?: return
        val blocking = versions.list(endpoint.id).firstOrNull { it.status != PipelineVersionStatus.DRAFT } ?: return
        throw DatapipelinesException(
            code = PipelineErrorCodes.Endpoint.VERSION_LAST_RELEASE,
            message =
                "Version ${blocking.version} of this API is ${blocking.status.name}: an API that holds a non-draft version " +
                    "is never deleted. Discard is per version, the API stays.",
            details =
                mapOf(
                    "endpoint_id" to endpoint.id.toString(),
                    "version" to blocking.version,
                    "status" to blocking.status.name,
                ),
        )
    }

    /** The APIs of the caller's workspace (§6's listing), through the promoter lens's API arm. */
    fun list(principal: AuthenticatedPrincipal): List<PublishedEndpoint> {
        val all = endpoints.findByWorkspace(principal.requireWorkspace().id)
        val lensed = apiLens(principal) ?: return all
        return all.filter { visible(it, lensed) }
    }

    /**
     * The legacy rows of the caller's workspace, flagged (#274). A legacy route is never a promotion row (its stored
     * path is no route key a receiver accepts), so a lensed reader is answered nothing.
     */
    fun listLegacy(principal: AuthenticatedPrincipal): List<EndpointRow.Legacy> {
        val legacy = endpoints.findLegacy(principal.requireWorkspace().id)
        apiLens(principal) ?: return legacy
        return emptyList()
    }

    /**
     * One API by path, or null when absent, in another workspace, or not a row of the lens's API arm. Resolves GET
     * when no method is supplied — the pre-#1037 contract of every path-addressed caller.
     */
    fun get(
        principal: AuthenticatedPrincipal,
        pathPattern: String,
        method: EndpointMethod = EndpointMethod.GET,
    ): PublishedEndpoint? = visibleOrNull(principal, endpoints.findByPath(EndpointPath.normalize(pathPattern), method))

    /** One API by id, under the same visibility as [get]. */
    fun getById(
        principal: AuthenticatedPrincipal,
        id: java.util.UUID,
    ): PublishedEndpoint? = visibleOrNull(principal, endpoints.findById(id))

    /**
     * The request-body contract of [endpoint]'s CURRENT version's exact pin (#1040) — the mode and the reading
     * transformers the authoring surfaces show; null when the API has no current version or its pin no longer resolves.
     * [endpoint] is one this service already answered under the caller's visibility ([list], [get], [create]).
     */
    fun bodyContract(endpoint: PublishedEndpoint): EndpointBodyContract? {
        val body = endpoint.current?.body ?: return null
        return pins.bodyContract(endpoint.workspaceId, body.pipelineName, body.pipelineVersion)
    }

    private fun visibleOrNull(
        principal: AuthenticatedPrincipal,
        endpoint: PublishedEndpoint?,
    ): PublishedEndpoint? {
        val found = endpoint?.takeIf { it.workspaceId == principal.requireWorkspace().id || principal.isSuperAdmin } ?: return null
        val lensed = apiLens(principal) ?: return found
        return found.takeIf { visible(it, lensed) }
    }

    /**
     * The promoter's API lens (promotion-tree-walk R2a at level 2: the APIs that are promotion rows, by route key), or
     * null when the view does not narrow (every role but the promoter — no cost).
     */
    private fun apiLens(principal: AuthenticatedPrincipal): ReadLens? {
        val view = lens?.viewFor(principal) ?: return null
        return view.endpoints.takeIf { view.isLensed }
    }

    /** An API is visible to a lensed reader exactly when the API arm admits its route key. */
    private fun visible(
        endpoint: PublishedEndpoint,
        lensed: ReadLens,
    ): Boolean = lensed.admits(EndpointRouteKey.of(endpoint.method, endpoint.pathPattern))

    companion object {
        /** enums.md — every API draft save, creation included (`created: true`); `endpoint.published` is history only. */
        const val AUDIT_DRAFT_SAVED = "endpoint.draft_saved"
        const val AUDIT_UNPUBLISHED = "endpoint.unpublished"
    }
}
