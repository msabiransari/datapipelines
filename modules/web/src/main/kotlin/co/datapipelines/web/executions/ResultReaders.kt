package co.datapipelines.web.executions

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPath
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.executor.ResultReader
import co.datapipelines.executor.ResultRouteClaim

/** Who is reading a stored result, per surface (#1288): always the authenticated principal, never a request value. */
object ResultReaders {
    /** The framework's own execution routes. */
    fun rest(principal: AuthenticatedPrincipal): ResultReader = of(principal, ResultReader.REST)

    /** The server-rendered pages and their partials. */
    fun screen(principal: AuthenticatedPrincipal): ResultReader = of(principal, ResultReader.SCREEN)

    /**
     * A published caller's concrete path, method and the operation resolved by that surface.
     */
    fun endpoint(
        principal: AuthenticatedPrincipal,
        businessPath: String,
        method: EndpointMethod,
        operationId: String?,
    ): ResultReader =
        of(principal, ResultReader.ENDPOINT)
            .copy(route = ResultRouteClaim(EndpointPath.normalize(businessPath), method.name, operationId))

    private fun of(
        principal: AuthenticatedPrincipal,
        channel: String,
    ) = ResultReader(principal.userId, principal.requireWorkspace().id, channel)
}
