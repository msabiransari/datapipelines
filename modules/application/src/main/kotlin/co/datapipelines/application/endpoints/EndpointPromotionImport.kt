package co.datapipelines.application.endpoints

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import java.util.UUID

/**
 * The receiver-only import of a promoted API (level 2; promotion-tree-walk D4, R7, R8) — the ONE path that writes an API
 * version without the authoring capability. A promotion receiver is authoring-DISABLED by construction, so the native
 * creation (an authoring DRAFT save) is not what it calls; this import shares the native validation (the path grammar,
 * the pin validator) and the persistence (the entity, its version rows, the ONE hash expression) and skips the capability
 * check by design.
 *
 * An API is a row of its own and is promoted at the SOURCE's numbers: every release is stored under the number the step
 * sends, with the hash the step sends, and nothing here chooses a number. It holds points 2 to 5 of the receiver's save
 * for the API family and nothing else: the path and the hash of a release (point 2), the classification reads (points 3
 * and 4 (ii)), the timeout bounds and the pin validation of a release the target lacks (4 (iii) (c), (d)), the route's
 * creation and the release's insert, and the pointer (point 5). It opens no transaction: the receiver's one transaction,
 * under the writer guard, holds every call. The pin's identity and hash (4 (iii) (b)) are the receiver's shared check.
 *
 * Reachability: no route, no MCP tool and no bean. The assembling configuration constructs it inside the
 * `EndpointPromotion` bean method and hands it to that one collaborator (`EndpointPromotionImportReachabilityTest`).
 */
class EndpointPromotionImport(
    private val endpoints: PublishedEndpointRepository,
    private val versions: PublishedEndpointVersionRepository,
    private val pipelines: PipelineRepository,
    private val pins: EndpointPinValidator,
    registry: EndpointRegistry,
    private val timeouts: EndpointPublishService.TimeoutBounds,
    writeGuard: MetadataWriterGuard = MetadataWriterGuard.NONE,
    private val stagedReservation: StagedVersionReservation = StagedVersionReservation.NONE,
) {
    /** No transaction of its own: the receiver's one transaction holds every write (`PromotionReceiveService`). */
    private val writes = EndpointWrites(endpoints, versions, registry, transactions = null, writeGuard = writeGuard)

    /** One received release of one route, as its step entry gives it. */
    data class Release(
        val method: EndpointMethod,
        val path: String,
        val version: Int,
        val bodyHash: String,
        val body: EndpointVersionBody,
    )

    /** A stored version row at a number, any status: what the classification reads. */
    data class StoredAt(
        val released: Boolean,
        val bodyHash: String,
    )

    /**
     * Point 2 — the path parsed by the publish route's own rule ([EndpointWrites.parsePath]): its three refusals answer as
     * they are, in its own order. The caller compares the parsed pattern with the sent path (one spelling).
     */
    fun parse(path: String): EndpointPath.Parsed = EndpointWrites.parsePath(path)

    /**
     * Point 2 (R8 (a)) — the release's `body_hash` recomputed from its four fields by the ONE expression the insert uses;
     * another value is `endpoint.promotion.hash_mismatch`. Runs for every release, the ones that will be `unchanged`
     * included.
     */
    fun refuseHashMismatch(release: Release) {
        if (versions.hashOf(release.body) == release.bodyHash) return
        throw DatapipelinesException(
            code = PipelineErrorCodes.Endpoint.PROMOTION_HASH_MISMATCH,
            message =
                "Release ${release.version} of the API ${routeOf(release)} does not match its hash: its content changed " +
                    "after the hash was taken. Promote it again from the source. Nothing was saved.",
            details = routeDetails(release),
        )
    }

    /** Points 3 and 4 (ii) — the version row of the route at the release's number, any status; null when none holds it. */
    fun storedAt(
        workspaceId: UUID,
        method: EndpointMethod,
        path: String,
        version: Int,
    ): StoredAt? =
        versions.findByPath(workspaceId, path, version, method)?.let { (_, stored) ->
            StoredAt(stored.status == PipelineVersionStatus.RELEASED, stored.bodyHash)
        }

    /** The route's entity and its pointer; null when the target does not have the route. */
    fun storedRoute(
        workspaceId: UUID,
        method: EndpointMethod,
        path: String,
    ): PublishedEndpointVersionRepository.EntityPointer? = versions.findEntity(workspaceId, method, path)

    /**
     * Point 4 (ii) — an existing route's row locked (class 4, `FOR UPDATE`) before the second classification, so an insert
     * of this step never meets a stored number. Nothing for a route the target does not have.
     */
    fun lockRoute(
        workspaceId: UUID,
        method: EndpointMethod,
        path: String,
    ) {
        storedRoute(workspaceId, method, path)?.let { versions.lockEntity(workspaceId, it.endpointId) }
    }

    /**
     * Point 4 — the route of [highest] created once, before the first insert, the way an API is created (the registry
     * guard, the target's own new id, switched on: D5), its three older columns written from the HIGHEST release the step
     * adds. A route another workspace holds is answered as creation answers it (`endpoint.path_conflict`, redacted). When
     * the highest release's pinned name resolves to no pipeline here the route is not created now: that release's pin
     * check refuses the step, and [land] creates it on demand for an earlier release whose pin was checked.
     */
    fun createRoute(
        workspaceId: UUID,
        parsed: EndpointPath.Parsed,
        highest: Release,
        actor: UUID,
    ) {
        val pipeline = pipelines.findByName(workspaceId, highest.body.pipelineName) ?: return
        writes.createRoute(workspaceId, parsed, highest.method, pipeline.id, highest.body, actor)
    }

    /**
     * A4 staging validation: enforces timeout bounds, cross-workspace and same-workspace path-overlap conflicts,
     * and native pin validation (path variables, method compatibility) without writing to `published_endpoints`
     * or invalidating `EndpointRegistry`.
     */
    fun validateForStaging(
        workspaceId: UUID,
        parsed: EndpointPath.Parsed,
        release: Release,
        stagedPipelines: PipelineResolver? = null,
    ) {
        refuseTimeoutOutOfBounds(release)
        writes.writeGuard.endpointRegistry(PipelineErrorCodes.Endpoint.WRITE_BUSY)
        endpoints.checkPathConflictForStaging(workspaceId, parsed, release.method)
        stagedReservation.requireRouteNotStagedConflict(
            workspaceId = workspaceId,
            pathPattern = parsed.pattern,
            method = release.method.name,
            allowExactSameRoute = true,
        )
        pins.checkForStaging(workspaceId, parsed, release.body, release.method, stagedPipelines)
    }

    /**
     * Point 4 (iii) for a release the target lacks, after the receiver's pin check (b): (c) the timeout taken as sent —
     * outside the target's bounds refuses, never clamped (O16); (d) the pin validation of a native save, RELEASED only and
     * for the route's method; then ONE RELEASED row at the SENT number.
     */
    fun land(
        workspaceId: UUID,
        parsed: EndpointPath.Parsed,
        release: Release,
        actor: UUID,
    ) {
        refuseTimeoutOutOfBounds(release)
        pins.check(workspaceId, parsed, release.body, EndpointPinValidator.Admission.RELEASED_ONLY, release.method)
        val route =
            storedRoute(workspaceId, release.method, release.path)?.endpointId
                ?: run {
                    val pipeline = checkNotNull(pipelines.findByName(workspaceId, release.body.pipelineName)) { "the pin was checked" }
                    writes.createRoute(workspaceId, parsed, release.method, pipeline.id, release.body, actor).id
                }
        writes.insertPromotedRelease(route, release.version, release.body, actor)
    }

    /** Point 5 (O13) — the pointer to [highest] only when the route has none. True when it was set. */
    fun setPointerIfNone(
        workspaceId: UUID,
        highest: Release,
    ): Boolean {
        val route = storedRoute(workspaceId, highest.method, highest.path) ?: return false
        if (route.currentVersion != null) return false
        writes.pointAt(route.endpointId, highest.version)
        return true
    }

    /** The route's pointer when it names a RELEASED version; null otherwise (R7.5: no draft number travels). */
    fun servingVersion(
        workspaceId: UUID,
        method: EndpointMethod,
        path: String,
    ): Int? {
        val pointer = storedRoute(workspaceId, method, path)?.currentVersion ?: return null
        val stored = versions.findByPath(workspaceId, path, pointer, method)?.second ?: return null
        return pointer.takeIf { stored.status == PipelineVersionStatus.RELEASED }
    }

    /**
     * R7.3 (O11) — the number is stored here with another body, or held by a version that is not RELEASED:
     * `endpoint.version.conflict`, reason `version_taken`. The message names the two ways on and never tells anyone to
     * delete an API (the product refuses that).
     */
    fun conflict(release: Release): DatapipelinesException =
        DatapipelinesException(
            code = PipelineErrorCodes.Endpoint.VERSION_CONFLICT,
            message = versionTakenMessage(routeOf(release), release.version),
            details = linkedMapOf<String, Any?>("reason" to REASON_VERSION_TAKEN) + routeDetails(release),
        )

    /**
     * R8 (b) — the API's missing-dependency refusal: the pinned name resolves to no pipeline here, or its release of that
     * number is absent or not RELEASED.
     */
    fun missingPipelineVersion(release: Release): DatapipelinesException =
        DatapipelinesException(
            code = PipelineErrorCodes.Endpoint.PIPELINE_VERSION_NOT_FOUND,
            message =
                "Release ${release.version} of the API ${routeOf(release)} pins pipeline '${release.body.pipelineName}' at " +
                    "version ${release.body.pipelineVersion}, which this server does not store as a release. Promote it " +
                    "first. Nothing was saved.",
            details =
                routeDetails(release) +
                    mapOf("pipeline" to release.body.pipelineName, "pipeline_version" to release.body.pipelineVersion),
        )

    /** R8 (c) — a timeout outside this target's two bounds; never clamped. */
    private fun refuseTimeoutOutOfBounds(release: Release) {
        val seconds = release.body.timeoutSeconds
        if (seconds in timeouts.minSeconds..timeouts.maxSeconds) return
        throw DatapipelinesException(
            code = PipelineErrorCodes.Endpoint.PROMOTION_TIMEOUT_OUT_OF_BOUNDS,
            message =
                "Release ${release.version} of the API ${routeOf(release)} has a timeout of $seconds seconds; this server " +
                    "allows ${timeouts.minSeconds} to ${timeouts.maxSeconds}. It was not stored, and nothing was saved.",
            details =
                routeDetails(release) +
                    mapOf("timeout_seconds" to seconds, "minimum" to timeouts.minSeconds, "maximum" to timeouts.maxSeconds),
        )
    }

    private fun routeOf(release: Release): String = "${release.method.name} ${release.path}"

    private fun routeDetails(release: Release): Map<String, Any?> =
        linkedMapOf("path" to release.path, "method" to release.method.name, "version" to release.version)

    companion object {
        /** `details.reason` of an API release number the target already holds otherwise (R7.3, O11). */
        const val REASON_VERSION_TAKEN = "version_taken"

        /**
         * O11's sentence, the receiver's and the sender's (rank 8): the number is taken here, and the two ways on. It
         * never says "delete".
         */
        fun versionTakenMessage(
            route: String,
            version: Int,
        ): String =
            "Version $version of the API $route is stored on the target with other content, so this API cannot be promoted " +
                "to that target. Two ways on: publish the API at a new path on the source and promote that one (its " +
                "numbers start fresh); or, where the target is a test server, rebuild the target empty. Nothing was saved."
    }
}
