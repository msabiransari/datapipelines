package co.datapipelines.web.executions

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
     * A published endpoint's caller. [businessPath] is the path the read came in under: the run's own route pin has to
     * cover it, so a key bound to two endpoints cannot read one's run under the other's path.
     */
    fun endpoint(
        principal: AuthenticatedPrincipal,
        businessPath: String,
    ): ResultReader =
        of(principal, ResultReader.ENDPOINT)
            .copy(route = ResultRouteClaim { pattern -> EndpointPath.covers(pattern, businessPath) })

    private fun of(
        principal: AuthenticatedPrincipal,
        channel: String,
    ) = ResultReader(principal.userId, principal.requireWorkspace().id, channel)
}
