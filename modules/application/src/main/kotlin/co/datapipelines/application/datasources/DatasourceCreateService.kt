package co.datapipelines.application.datasources

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/**
 * The D8 create binding, as a port.
 *
 * `DatasourceWorkspaceRules` — the one component that answers "who may write what" for the REST
 * surface AND the UI form partial — lives in `web`, which sits ABOVE this module and can never
 * be depended on from here (module-structure §5.10). So the rule is INJECTED rather than
 * imported, exactly as `web` supplies `DatasourceReferences` to `datasources`. One rules
 * instance, one Spring bean, both surfaces: there is no second copy of the permission matrix,
 * which is the whole failure this seam avoids.
 */
fun interface DatasourceCreateBinding {
    /**
     * Resolves the workspace a new datasource binds to, or `null` for a global one, applying
     * the D8 gates (member gate, admin-only `global`, accessible `workspace`) and the #186
     * in-process gate: [dialect] + [jdbcUrl] decide whether the registration runs an engine
     * inside the server's own process (H2 mem/file, DuckDB, SQLite), which is a
     * **super-admin-only** act whatever `member-datasources-enabled` says.
     */
    fun resolve(
        principal: AuthenticatedPrincipal,
        global: Boolean?,
        workspaceName: String?,
        dialect: Dialect,
        jdbcUrl: String,
    ): UUID?
}

/**
 * Registering a datasource — the ONE validated path behind `POST /api/v1/datasources`
 * (rest-api.md §9.1). It also served the `datasources_create` MCP tool until 094 removed that
 * tool from the surface — no credential travels through an agent (mcp-server.md §4.1).
 *
 * The sequence is exactly what `DatasourcesController.create` used to inline, moved here whole:
 *
 * 1. bind the §3.1 payload ([DatasourcePayloadBinder], `password` required);
 * 2. read `readonly`, and resolve the workspace binding through the D8 rules
 *    ([DatasourceCreateBinding] — `global` is admin-only, an explicit `workspace` must be one
 *    the caller can reach);
 * 3. refuse a name already taken — the datasource name namespace is flat and GLOBAL across
 *    workspaces by design (datasources design §3), so this is `datasource.validation.
 *    duplicate_name` even when the existing row belongs to a workspace the caller cannot see;
 * 4. save through the registry, which owns §9 validation, the save-time test pool build, the
 *    AES-GCM encryption of the password and pool invalidation.
 *
 * ## Where it lives, and why
 *
 * `modules/application` — module-structure §5.10's cross-aggregate use-case layer, below `web`
 * and `mcp-server` and above the domain modules. The single-aggregate twin of `PipelineService`
 * would be `modules/datasources`, but this use case needs the `auth` principal and the D8 rules
 * as well as the registry, and `datasources` may depend on `typesystem` alone (§5.4). A use case
 * that needs more than one aggregate lives here — which is exactly what §5.10 says.
 *
 * ## What it deliberately does NOT do
 *
 * No `HttpStatus`, no `ApiResponse`, no MCP wire type; failures are [DatapipelinesException]s
 * carrying a §13 code, and shaping a response is each surface's job. It also does not emit an
 * audit event of its own: the REST create never did (the registry's audit sink is
 * `DatasourceAuditSink.NONE` in the assembled application, and datasources.md §7.4 registers
 * DECRYPTION points, not registrations), and every MCP call — this one declared `mutating` —
 * is audited at `McpToolDispatcher`'s single choke point as `mcp.tool.called` plus
 * `mcp.tool.write`. Adding a third, service-level event here would have been a new audit
 * surface this round did not rule on, spelled as if it were an extraction.
 */
class DatasourceCreateService(
    private val datasources: DatasourceRegistry,
    private val binding: DatasourceCreateBinding,
    private val grants: DatasourceGrantRepository,
    /**
     * #841 (G0): the datasource writer guarding the registration and its grant commit under; the directly constructed
     * unit-test default is unguarded, production wires the shared bean (`DomainConfiguration`).
     */
    private val writes: co.datapipelines.datasources.DatasourceWriteGuarding =
        co.datapipelines.datasources.DatasourceWriteGuarding.UNGUARDED,
) {
    /**
     * Registers the datasource described by [body] on behalf of [principal].
     *
     * @return the saved row, exactly as the registry stored it — the caller renders it
     *   (§3.2's `password_set: true`; the password itself is never returned by any surface).
     * @throws DatapipelinesException with a §13 code: a payload-shape problem, the D8 binding
     *   refusal, `datasource.validation.duplicate_name`, or anything §9 validation raises.
     */
    fun create(
        body: JsonNode,
        principal: AuthenticatedPrincipal,
    ): Datasource {
        val bound =
            DatasourcePayloadBinder.bind(body, requirePassword = true).copy(
                isReadonly = DatasourcePayloadBinder.booleanFlag(body, "readonly") ?: false,
            )
        val datasource =
            bound.copy(
                ownerWorkspaceId =
                    binding.resolve(
                        principal,
                        DatasourcePayloadBinder.booleanFlag(body, "global"),
                        DatasourcePayloadBinder.workspaceNameOf(body),
                        // The #186 in-process gate reads what the registration WOULD run — the
                        // bound dialect and URL, not the request's raw strings.
                        bound.dialect,
                        bound.jdbcUrl,
                    ),
            )
        if (datasources.exists(datasource.name)) {
            throw DatapipelinesException(
                PipelineErrorCodes.Datasource.DUPLICATE_NAME,
                "A datasource named '${datasource.name}' already exists.",
                mapOf("datasource_name" to datasource.name),
            )
        }
        // #841 (G0): the registration and the grant it implies commit together, under the datasource's prerequisite
        // key and the owning workspace (the registry's and the grant's own guarded writes join this transaction).
        return writes.definition(datasource.name, listOf(datasource.ownerWorkspaceId)) {
            // #1349: rechecked under the datasource key this block holds, so a concurrent registration of the name loses here.
            if (datasources.exists(datasource.name)) {
                throw DatapipelinesException(
                    PipelineErrorCodes.Datasource.DUPLICATE_NAME,
                    "A datasource named '${datasource.name}' already exists.",
                    mapOf("datasource_name" to datasource.name),
                )
            }
            val saved = datasources.save(datasource, principal.userId)
            // D-R7: visibility is the grant, and registering a datasource you then cannot see would
            // be a bug wearing a rule's clothes. A workspace-owned datasource is granted to its own
            // workspace here; an INSTANCE datasource (no owner) is granted to nothing — a super
            // admin grants it explicitly, which is the decision the design wants made out loud.
            saved.ownerWorkspaceId?.let { owner -> grants.grantOnRegistration(saved.name, owner, principal.userId) }
            saved
        }
    }
}
