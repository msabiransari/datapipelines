package co.datapipelines.web.endpoints

import co.datapipelines.application.endpoints.EndpointPath
import co.datapipelines.application.endpoints.PublishedEndpoint
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.executor.ResultAccessPins
import co.datapipelines.executor.ResultAudience

/**
 * The access pins of a run a published endpoint starts (#1288): the key that called, and the concrete path, method and
 * API version it was served under. Every later read of the run is held to them, so another route cannot claim it.
 */
internal fun endpointResultAccess(
    endpoint: PublishedEndpoint,
    businessPath: String,
    apiVersion: Int,
    principal: AuthenticatedPrincipal,
): ResultAccessPins =
    ResultAccessPins(
        callerId = principal.userId,
        actorId = principal.userId,
        workspaceId = endpoint.workspaceId,
        audience = ResultAudience.ENDPOINT,
        method = endpoint.method.name,
        normalizedRoute = EndpointPath.normalize(businessPath),
        operationId = "endpoint:${endpoint.id}",
        operationVersion = apiVersion,
        keyId = principal.keyId,
    )
