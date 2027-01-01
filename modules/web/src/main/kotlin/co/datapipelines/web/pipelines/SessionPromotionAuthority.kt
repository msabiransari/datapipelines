package co.datapipelines.web.pipelines

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PrincipalLiveness
import co.datapipelines.auth.RoleRequiredException
import co.datapipelines.auth.UserService
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceService
import java.util.UUID

/**
 * The promoter's CURRENT authority, resolved again through the one session path while a press runs: the user is active, the
 * workspace is live, and the role held there now carries [Permission.PROMOTION_PROMOTE]. It reads the auth module's liveness
 * cache, so a change made on another replica is seen within that cache's window.
 */
class SessionPromotionAuthority(
    private val users: UserService,
    private val workspaces: WorkspaceService,
    private val workspaceRows: WorkspaceRepository,
    private val liveness: PrincipalLiveness,
) : PromotionSendAuthority {
    override fun require(
        workspaceId: UUID,
        actor: UUID,
    ) {
        val workspace = workspaceRows.findById(workspaceId)?.takeUnless { it.isDeleted }
        if (workspace == null || !promotes(workspace, actor)) {
            throw RoleRequiredException(Permission.PROMOTION_PROMOTE, null, workspace?.name)
        }
    }

    private fun promotes(
        workspace: Workspace,
        actor: UUID,
    ): Boolean {
        val user = users.snapshot(actor) ?: return false
        if (liveness.check(actor, PrincipalLiveness.Pin(workspace.id, workspace.name)) != null) return false
        val session =
            AuthenticatedPrincipal(
                userId = user.id,
                email = user.email,
                displayName = user.displayName,
                authMethod = AuthMethod.OIDC,
                workspaceName = workspace.name,
                superAdmin = user.isAdmin,
            )
        val context = workspaces.contextFor(session, workspace.name)?.takeIf { it.id == workspace.id } ?: return false
        return session.copy(workspace = context).isPromoter
    }
}
