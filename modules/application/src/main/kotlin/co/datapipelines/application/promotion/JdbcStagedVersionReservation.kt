package co.datapipelines.application.promotion

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPath
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.VisualizationErrorCodes
import java.util.UUID

/**
 * JDBC-backed [StagedVersionReservation] enforcing A4 cross-writer reservations against `promotion_staged_version`
 * under the caller's existing `MetadataWriterGuard` transaction (#1291 A4).
 */
class JdbcStagedVersionReservation(
    private val stagedVersions: PromotionStagedVersionRepository,
) : StagedVersionReservation {
    override fun requireVersionNotStaged(
        workspaceId: UUID,
        familyWire: String,
        identityComponents: List<String>,
        version: Int,
        action: String,
    ) {
        val family = FamilyKey(familyWire)
        val key = LogicalObjectKey(identityComponents)
        val existing = stagedVersions.findExact(workspaceId, family, key, version) ?: return
        throw DatapipelinesException(
            code = versionConflictCode(familyWire),
            message =
                "Version $version of $familyWire '${existing.logicalName}' is reserved in promotion staging; " +
                    "$action cannot overwrite or expose a staged version.",
            details =
                linkedMapOf(
                    "reason" to "staged_version_reserved",
                    "family" to familyWire,
                    "version" to version,
                    "action" to action,
                ),
        )
    }

    override fun requireNameNotStaged(
        workspaceId: UUID,
        familyWire: String,
        logicalName: String,
        expectedIdentity: List<String>?,
    ) {
        val family = FamilyKey(familyWire)
        val colliding =
            if (expectedIdentity == null) {
                stagedVersions.findByName(workspaceId, family, logicalName).firstOrNull()?.canonicalIdentity
            } else {
                stagedVersions.existsNameOwnedByOther(workspaceId, family, logicalName, LogicalObjectKey(expectedIdentity))
            } ?: return
        throw DatapipelinesException(
            code = PipelineErrorCodes.Versioning.PROMOTION_NAME_HELD,
            message = "Name '$logicalName' of $familyWire is reserved by a staged version in this workspace.",
            details =
                linkedMapOf(
                    "reason" to "staged_name_reserved",
                    "family" to familyWire,
                    "name" to logicalName,
                    "held_by" to colliding.components.joinToString(":"),
                ),
        )
    }

    override fun requireIdentityNotStaged(
        workspaceId: UUID,
        familyWire: String,
        identityComponents: List<String>,
        action: String,
    ) {
        val family = FamilyKey(familyWire)
        val key = LogicalObjectKey(identityComponents)
        if (!stagedVersions.existsAnyIdentity(workspaceId, family, key)) return
        throw DatapipelinesException(
            code = versionConflictCode(familyWire),
            message = "Identity of $familyWire is reserved in promotion staging; $action cannot collide with staged versions.",
            details =
                linkedMapOf(
                    "reason" to "staged_identity_reserved",
                    "family" to familyWire,
                    "action" to action,
                ),
        )
    }

    override fun requireRouteNotStagedConflict(
        workspaceId: UUID,
        pathPattern: String,
        method: String,
        allowExactSameRoute: Boolean,
    ) {
        val candidate = EndpointPath.parse(pathPattern).getOrNull() ?: return
        val candidateMethod = EndpointMethod.of(method) ?: return
        val stagedRoutes =
            stagedVersions
                .listAllForFamily(FamilyKey.API_ENDPOINT)
                .distinctBy { it.workspaceId to it.canonicalIdentity }
        stagedRoutes.forEach { row ->
            checkSingleStagedRoute(workspaceId, candidate, candidateMethod, allowExactSameRoute, row)
        }
    }

    private fun checkSingleStagedRoute(
        workspaceId: UUID,
        candidate: EndpointPath,
        candidateMethod: EndpointMethod,
        allowExactSameRoute: Boolean,
        row: PromotionStagedVersionRecord,
    ) {
        val comps = row.canonicalIdentity.components
        val existingMethod = comps.getOrNull(1)?.let(EndpointMethod::of)
        if (comps.size != 2 || existingMethod != candidateMethod) return
        val existingPath = comps[0]
        val sameWorkspace = row.workspaceId == workspaceId
        if (sameWorkspace && existingPath == candidate.pattern) {
            if (!allowExactSameRoute) {
                throw stagedRouteConflict(
                    message = "Route '${candidateMethod.name} ${candidate.pattern}' is reserved in promotion staging.",
                    details =
                        linkedMapOf(
                            "reason" to "staged_route_reserved",
                            "path" to candidate.pattern,
                            "method" to candidateMethod.name,
                        ),
                )
            }
            return
        }
        val parsedExisting = EndpointPath.parse(existingPath).getOrNull() ?: return
        if (EndpointPath.overlaps(candidate, parsedExisting)) {
            throw overlapConflict(sameWorkspace, candidate.pattern, existingPath, candidateMethod.name)
        }
    }

    private fun stagedRouteConflict(
        message: String,
        details: Map<String, Any?>,
    ): DatapipelinesException =
        DatapipelinesException(
            code = PipelineErrorCodes.Endpoint.PATH_CONFLICT,
            message = message,
            details = details,
        )

    private fun overlapConflict(
        sameWorkspace: Boolean,
        candidatePattern: String,
        existingPath: String,
        method: String,
    ): DatapipelinesException =
        if (sameWorkspace) {
            stagedRouteConflict(
                message = "Path '$candidatePattern' overlaps staged route '$existingPath' in this workspace.",
                details =
                    linkedMapOf(
                        "reason" to "staged_route_overlap",
                        "path" to candidatePattern,
                        "conflicting_path" to existingPath,
                        "method" to method,
                    ),
            )
        } else {
            stagedRouteConflict(
                message = "Path '$candidatePattern' conflicts with an existing route.",
                details = linkedMapOf("path" to candidatePattern, "method" to method),
            )
        }

    companion object {
        private fun versionConflictCode(familyWire: String): String =
            when (familyWire) {
                FamilyKey.TEMPLATE.wire -> PipelineErrorCodes.Template.VERSION_CONFLICT
                FamilyKey.PARAMETER_SET.wire -> ParameterErrorCodes.VERSION_CONFLICT
                FamilyKey.PIPELINE.wire -> PipelineErrorCodes.Versioning.VERSION_CONFLICT
                FamilyKey.VISUALIZATION.wire -> VisualizationErrorCodes.VERSION_CONFLICT
                FamilyKey.DASHBOARD.wire -> DashboardErrorCodes.VERSION_CONFLICT
                FamilyKey.API_ENDPOINT.wire -> PipelineErrorCodes.Endpoint.VERSION_CONFLICT
                else -> "$familyWire.version.conflict"
            }
    }
}
