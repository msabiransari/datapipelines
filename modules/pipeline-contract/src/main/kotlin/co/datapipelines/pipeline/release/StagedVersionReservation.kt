package co.datapipelines.pipeline.release

import java.util.UUID

/**
 * Cross-writer reservation seam against `promotion_staged_version` (#1291 A4).
 *
 * Wired in `web` over `PromotionStagedVersionRepository` so local save, import, restore, and pointer-switch writers
 * across every family refuse identity, logical-name, exact-version, and route-overlap collisions under their existing
 * `MetadataWriterGuard` locks without adding module edges from family modules to promotion storage.
 */
interface StagedVersionReservation {
    /** Refuses with a 409 family conflict when `(workspaceId, familyWire, identityComponents, version)` is staged. */
    fun requireVersionNotStaged(
        workspaceId: UUID,
        familyWire: String,
        identityComponents: List<String>,
        version: Int,
        action: String,
    ) = Unit

    /** Refuses with 409 `pipeline.promotion.name_held` when [logicalName] is held by another staged identity (or any when null). */
    fun requireNameNotStaged(
        workspaceId: UUID,
        familyWire: String,
        logicalName: String,
        expectedIdentity: List<String>? = null,
    ) = Unit

    /** Refuses with a 409 family conflict when `(workspaceId, familyWire, identityComponents)` has any staged version. */
    fun requireIdentityNotStaged(
        workspaceId: UUID,
        familyWire: String,
        identityComponents: List<String>,
        action: String,
    ) = Unit

    /** Refuses with 409 `endpoint.path_conflict` when `(pathPattern, method)` collides with a staged API route. */
    fun requireRouteNotStagedConflict(
        workspaceId: UUID,
        pathPattern: String,
        method: String,
        allowExactSameRoute: Boolean = false,
    ) = Unit

    object NONE : StagedVersionReservation
}
