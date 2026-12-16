package co.datapipelines.web.endpoints

import co.datapipelines.application.endpoints.EndpointAuthorizer
import co.datapipelines.application.endpoints.EndpointGrants
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRegistry
import co.datapipelines.application.endpoints.PublishedEndpointRepository
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.auth.ApiKeyRepository
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceLiveness
import co.datapipelines.executor.ResultAccessDecision
import co.datapipelines.executor.ResultAccessPins
import co.datapipelines.executor.ResultAudience
import co.datapipelines.executor.ResultOriginAuthorizer
import co.datapipelines.executor.ResultReader
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import java.time.Instant

/** Revalidates the original GET route and initiating key before binding or delivering a result. */
class EndpointOriginAuthorizer(
    private val registry: EndpointRegistry,
    private val endpoints: PublishedEndpointRepository,
    private val versions: PublishedEndpointVersionRepository,
    private val pipelines: PipelineRepository,
    private val keys: ApiKeyRepository,
    private val grants: EndpointGrants,
    private val workspaceLiveness: WorkspaceLiveness,
    private val authoring: AuthoringGuard,
) : ResultOriginAuthorizer {
    internal enum class Refusal { ORIGIN_UNAVAILABLE, KEY_NOT_BOUND }

    override fun authorize(
        pins: ResultAccessPins,
        reader: ResultReader,
    ): ResultAccessDecision =
        if (checksGetOrigin(pins, reader) && refusal(pins) != null) {
            ResultAccessDecision.DENIED
        } else {
            ResultAccessDecision.ALLOWED
        }

    private fun checksGetOrigin(
        pins: ResultAccessPins,
        reader: ResultReader,
    ): Boolean =
        reader.channel == ResultReader.ENDPOINT &&
            pins.audience == ResultAudience.ENDPOINT &&
            pins.method == EndpointMethod.GET.name

    internal fun refusal(pins: ResultAccessPins): Refusal? {
        if (!originIsLive(pins)) return Refusal.ORIGIN_UNAVAILABLE
        val principal = livePrincipal(pins) ?: return Refusal.KEY_NOT_BOUND
        return Refusal.KEY_NOT_BOUND.takeUnless {
            grants.at(pins.normalizedRoute, principal, pins.workspaceId).read() is EndpointAuthorizer.Decision.Allowed
        }
    }

    private fun originIsLive(pins: ResultAccessPins): Boolean {
        val resolved =
            registry
                .matcher()
                .matchAll(pins.normalizedRoute, EndpointMethod.GET)
                .singleOrNull()
                ?.takeIf { it.workspaceId == pins.workspaceId && "endpoint:${it.id}" == pins.operationId }
                ?.takeIf { workspaceLiveness.isActive(it.workspaceId) }
                ?.let { endpoints.findById(it.workspaceId, it.id) }
                ?.takeIf { it.isEnabled }
                ?: return false
        val api = versions.findCurrent(resolved.id)?.takeIf { servable(it.status) } ?: return false
        val pipeline = pipelines.findByName(pins.workspaceId, api.body.pipelineName) ?: return false
        return pipelines.findVersionDetail(pins.workspaceId, pipeline.id, api.body.pipelineVersion)?.let { servable(it.status) } == true
    }

    private fun servable(status: PipelineVersionStatus): Boolean =
        PipelineVersionStatus.eligibleForPointer(status, draftsEligible = authoring.developmentPosture)

    private fun livePrincipal(pins: ResultAccessPins): AuthenticatedPrincipal? {
        val key =
            pins.keyId
                ?.let(keys::findById)
                ?.takeIf { it.isEndpointKey && it.role == KeyRole.API_CALLER && !it.isRevoked }
                ?.takeIf { it.workspaceId == pins.workspaceId && it.userId == pins.callerId }
                ?.takeIf { it.expiresAt?.isAfter(Instant.now()) != false }
                ?: return null
        return AuthenticatedPrincipal(
            userId = key.userId,
            email = "",
            displayName = key.name,
            authMethod = AuthMethod.API_KEY,
            keyId = key.id,
            workspace = WorkspaceContext(key.workspaceId, key.workspaceName),
            keyKind = key.kind,
            keyRole = key.role,
        )
    }
}
