package co.datapipelines.web.endpoints

import co.datapipelines.application.endpoints.EndpointAuthorizer
import co.datapipelines.application.endpoints.EndpointKeyBindingRepository
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPath
import co.datapipelines.application.endpoints.EndpointRegistry
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.executions.CsvDownloadConverter
import co.datapipelines.web.executions.ExecutionMetadataProjection
import co.datapipelines.web.executions.ExecutionVisibility
import co.datapipelines.web.executions.ResultCursor
import co.datapipelines.web.executions.ResultReaders
import org.springframework.http.ResponseEntity
import java.util.UUID

/**
 * Business-path result paging (keys v2 A16/B3, #233) — `GET /api/<category>/v<n>/<path>/executions/{id}`
 * and `…/executions/{id}/result`, the two reads a published endpoint's caller was given on the
 * FRAMEWORK's own execution routes and now gets under the business path it is bound to. The
 * framework reads (`/api/v1/executions/{id}`[`/result`]) are session-only from keys v2 on; this
 * is the key's whole remaining reach for its own runs.
 *
 * ## Why this is reached THROUGH the serve controller
 *
 * The published subtree is one catch-all mapping (`PublishedEndpointController`, R-EP5): paging
 * paths — whose middle is a variable-length business path — cannot be separated from serving at
 * the mapping level without shadowing it. So the serve handler recognises the paging suffix and
 * delegates here; the mapping the walk sees stays the serve route's, and every rule the serve
 * path already applies is inherited for free: sessions are refused before this runs
 * (`auth.session.required`, the serve route's answer), an `mcp` or `server` key never passes the
 * kind table, and `ScopeInterceptor.reachableBy` admits an `endpoint` key to the whole published
 * tree only.
 *
 * ## The rule, in order (§5's resolve-authorise shape, kept)
 *
 * 1. **Bound** — the same hierarchical walk the serve path applies ([EndpointAuthorizer] over
 *    the business path's ancestors, the key's OWN workspace's bindings): the first ancestor
 *    carrying any binding decides, and an unbound path authorises nothing. "Bound to that path"
 *    (B3) is this walk, nothing looser.
 * 2. **Own** — the execution must exist in the key's pinned workspace AND be one the key
 *    STARTED ([ExecutionVisibility]: since V34 the run's `executed_by` is the key's identity).
 *    Anyone else's run — another key's, a person's — is the plain
 *    `404 result.execution_not_found`: the URL is not a capability.
 *    The run's route pin has to cover the path too (#1288): a key bound to two endpoints reads a run under the path
 *    that started it, and under another one it is the same not-found answer, before the store is asked anything.
 * 3. Then the identical semantics the framework route serves: the §10.2 metadata projection
 *    (shared, never re-derived), and the §7 result cursor's format/status/TTL table.
 *
 * ## A run a published mutation started (#1039)
 *
 * Decided FIRST, before rule 1: when [PublishedMutationOrigins] finds this key's reservation for the id, the run is
 * read only through its initiating grant (a write-only key holds no GET binding, so rule 1 would refuse it), with a
 * status projection that relays no parameters or failure text and a `204` result for a zero-caller run. Every other
 * id takes rules 1–3 unchanged, whose ownership check refuses another key's mutation run as not found.
 */
class PublishedExecutionPagingService(
    private val executions: ExecutionRepository,
    private val cursor: ResultCursor,
    private val visibility: ExecutionVisibility,
    private val metadata: ExecutionMetadataProjection,
    private val authorizer: EndpointAuthorizer,
    private val bindings: EndpointKeyBindingRepository,
    /** #1039 — the mutation-origin rule; null only where a test builds the GET reads alone. */
    private val mutationOrigins: PublishedMutationOrigins? = null,
    private val registry: EndpointRegistry? = null,
) {
    /**
     * `GET …/executions/{id}` — the §10.2 metadata of a run the key started, under the business
     * path it is bound to.
     */
    fun executionMetadata(
        businessPath: String,
        executionId: UUID,
        principal: AuthenticatedPrincipal,
    ): ResponseEntity<Any> {
        mutationOriginOf(executionId, principal)?.let { origin ->
            val origins = requireNotNull(mutationOrigins)
            origins.requireInitiatingGrant(origin, businessPath, principal)
            val workspaceId = principal.requireWorkspace().id
            val record = executions.findById(workspaceId, executionId)
            val reader = ResultReaders.endpoint(principal, businessPath, origin.method, "endpoint:${origin.endpointId}")
            val projection = record?.let { metadata.project(it, workspaceId, reader, includeResult = false) }
            return ResponseEntity.ok(ApiResponse.of(origins.statusOf(origin, record, projection)))
        }
        requireBound(businessPath, principal)
        val record = ownExecution(executionId, principal)
        val reader = getReader(principal, businessPath)
        val projection = metadata.project(record, principal.requireWorkspace().id, reader, includeResult = true)
        return ResponseEntity.ok(ApiResponse.of(projection))
    }

    /**
     * `GET …/executions/{id}/result` — the §7 cursor under the business path: `format=json`
     * pages through the envelope, `csv` streams. The format/status table and its codes are the
     * cursor's, unchanged.
     */
    fun executionResult(
        businessPath: String,
        executionId: UUID,
        principal: AuthenticatedPrincipal,
        offset: Long?,
        limit: Int?,
        format: String?,
    ): ResponseEntity<Any> {
        val origin = mutationOriginOf(executionId, principal)
        if (origin != null) {
            requireNotNull(mutationOrigins).requireInitiatingGrant(origin, businessPath, principal)
        } else {
            requireBound(businessPath, principal)
        }
        val chosen = cursor.formatOf(format)
        val reader =
            if (origin == null) {
                getReader(principal, businessPath)
            } else {
                ResultReaders.endpoint(principal, businessPath, origin.method, "endpoint:${origin.endpointId}")
            }
        val readable = cursor.readable(executionId, principal, reader)
        // A zero-caller mutation succeeded and produced no rows by design: nothing to page (published-mutation-apis §4).
        if (origin != null && !origin.hasCaller) return ResponseEntity.noContent().build()
        return if (chosen == ResultCursor.FORMAT_CSV) {
            ResponseEntity.ok().contentType(CsvDownloadConverter.TEXT_CSV).body<Any>(cursor.openCsv(readable))
        } else {
            val page = cursor.jsonPage(readable, offset ?: 0L, limit)
            ResponseEntity.ok(ApiResponse.of(page))
        }
    }

    private fun getReader(
        principal: AuthenticatedPrincipal,
        businessPath: String,
    ): co.datapipelines.executor.ResultReader {
        val path = EndpointPath.normalize(businessPath)
        val endpoint =
            registry
                ?.matcher()
                ?.matchAll(path, EndpointMethod.GET)
                ?.singleOrNull()
                ?.takeIf { it.isEnabled && it.workspaceId == principal.requireWorkspace().id }
        return ResultReaders.endpoint(principal, path, EndpointMethod.GET, endpoint?.let { "endpoint:${it.id}" })
    }

    /**
     * Rule 1 — BOUND. The hierarchical walk over the BUSINESS path (the paging suffix removed),
     * against the pinned workspace's bindings. Refused with the serve path's own codes and
     * statuses, so a caller paging under an unbound path learns exactly what a caller SERVING
     * an unbound path learns.
     */
    private fun requireBound(
        businessPath: String,
        principal: AuthenticatedPrincipal,
    ) {
        if (principal.authMethod != AuthMethod.API_KEY) {
            // Sessions are refused by the serve handler before this runs; this is the second line.
            throw ApiException(
                PipelineErrorCodes.Auth.SESSION_REQUIRED,
                "Published endpoints are a machine surface: present an API key, not a browser session.",
                emptyMap(),
            )
        }
        val workspaceId = principal.requireWorkspace().id
        val ancestors = EndpointPath.ancestors(businessPath)
        val decision =
            authorizer.authorize(businessPath, principal, workspaceId, bindings.findByPrefixes(ancestors, workspaceId))
        if (decision is EndpointAuthorizer.Decision.Refused) {
            throw DatapipelinesException(
                code = decision.code,
                message = decision.message,
                details = mapOf("path" to businessPath),
            )
        }
    }

    private fun mutationOriginOf(
        executionId: UUID,
        principal: AuthenticatedPrincipal,
    ) = if (principal.authMethod == AuthMethod.API_KEY) mutationOrigins?.originOf(executionId, principal) else null

    /**
     * Rule 2 — OWN. The run must live in the key's pinned workspace and be one the key started;
     * anything else is the not-found answer, never a 403 (the URL is not a capability).
     */
    private fun ownExecution(
        executionId: UUID,
        principal: AuthenticatedPrincipal,
    ) = executions
        .findById(principal.requireWorkspace().id, executionId)
        ?.takeIf { visibility.visible(it, principal, executionId) }
        ?: throw ApiErrors.executionNotFound(executionId.toString())
}
