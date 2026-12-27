package co.datapipelines.auth

import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * The out-of-the-box workspace (D-R11): `demo`, seeded at first boot, and the workspace every
 * user with no membership becomes a VIEWER of on first login.
 *
 * No migration inserts the row (`V23__rbac_core.sql` says so, and why): this seeder is the
 * single authority for it, on a fresh database and on every later boot, because it also seeds
 * the example content, which SQL cannot do — and it is **idempotent across restarts** (O-3).
 *
 * ## What creation grants
 * `create()` grants `demo` every instance datasource (owned by no workspace) through
 * [InstanceDatasourceGrants], the managed lake among them when it is enabled: the managed-lake
 * registrar registers that row while the beans are created, before this seeder runs from
 * `afterSingletonsInstantiated()`, so its grant is installed during startup, before the first
 * freshness tick (#881, pinned by `DemoWorkspaceManagedLakeGrantE2eTest`). A
 * `demo` created while the lake was disabled is granted by the boot that enables it. This
 * seeder does not call `WorkspaceService.create`, so the creation-time managed grant of #823
 * is not its path.
 *
 * ## O-3: a deactivated `demo` is never recreated
 * `demo` is deactivated like any other workspace, and a seeder that re-creates what an operator
 * deliberately turned off is a seeder that cannot be turned off. So the check is "does a row
 * named `demo` exist", NOT "is there an active one": a deactivated row is present, the seeder
 * does nothing, and first-login viewers land on the no-workspace state instead.
 *
 * Nothing here is configurable. The owner ruled the BEHAVIOUR, not a knob (design §5):
 * "the only workspace which comes out of the box is demo and every user who logs in using
 * social will be a member of demo workspace as viewer."
 */
class DemoWorkspaceSeeder(
    private val workspaceRepository: WorkspaceRepository,
    private val auditLogger: AuditLogger,
    private val userService: UserService,
    private val contentSeeder: WorkspaceContentSeeder? = null,
    /**
     * #1349 A2: the new demo's affected set is verified (a nonmember takes zero reservations) before the row is created.
     * Kept before [instanceDatasourceGrants], which stays last so a trailing lambda still binds to that fun interface.
     */
    private val lifecycleFence: WorkspaceLifecycleFence = WorkspaceLifecycleFence.NONE,
    private val instanceDatasourceGrants: InstanceDatasourceGrants = InstanceDatasourceGrants.NONE,
) {
    private val log = LoggerFactory.getLogger(DemoWorkspaceSeeder::class.java)

    /**
     * Ensures the `demo` row exists, or leaves it exactly as it is. Returns the row when one
     * exists after this call — active or not — and null only when creation lost a race it then
     * could not re-read, which is a fault worth seeing rather than a silent null.
     */
    fun ensureDemoWorkspace(): Workspace? {
        workspaceRepository.findByName(DEMO_WORKSPACE)?.let { existing ->
            if (!existing.isActive) {
                log.info("Demo workspace exists and is deactivated; leaving it alone (O-3)")
            }
            return existing
        }
        return create()
    }

    /**
     * Makes [userId] a VIEWER of `demo` when they hold no membership at all (D-R11, first
     * login). Returns the context to stamp, or null when there is nothing to join — no `demo`
     * row, or a deactivated one, in which case the caller returns the "no workspace" state and
     * round 2 draws the page for it.
     *
     * Deliberately conditional on holding NO membership: a user removed from `demo` on purpose
     * must not be re-added by their next login, which is the same rule O-3 states for the
     * workspace itself.
     */
    fun joinDemoIfUnaffiliated(userId: UUID): WorkspaceContext? {
        val demo = workspaceRepository.findByName(DEMO_WORKSPACE)?.takeIf { it.isActive } ?: return null
        if (workspaceRepository.membershipsOf(userId).isNotEmpty()) return null
        workspaceRepository.addMember(demo.id, userId, WorkspaceRole.VIEWER)
        auditLogger.log(
            event = "workspace.member_added",
            userId = userId,
            details =
                mapOf(
                    "workspace" to demo.name,
                    "member_user_id" to userId.toString(),
                    "role" to WorkspaceRole.VIEWER.wire,
                    "reason" to "first_login_demo_viewer",
                ),
        )
        log.info("First login with no membership: user_id={} joined '{}' as viewer", userId, demo.name)
        return WorkspaceContext(demo.id, demo.name, WorkspaceRole.VIEWER)
    }

    /**
     * #1349 A2: creation, its grants, its content seed and its success audit are one deferred unit. A bootstrap entry the
     * demo's datasources come from that was deferred, or a Pages refusal for the demo's workspace id (409
     * page.recovery_hold, 503 page.unavailable), defers it whole: nothing is created and the callers see the absent demo
     * (not advertised ready, no endpoints published). A restart after reconciliation reruns it.
     */
    private fun create(): Workspace? {
        if (instanceDatasourceGrants.deferred()) {
            log.warn("event=auth.workspace.demo_deferred reason=bootstrap_entry_deferred message=\"demo creation waits for a restart\"")
            return null
        }
        return try {
            lifecycleFence.creation(DEMO_WORKSPACE_ID) { listOfNotNull(createRow()) }.firstOrNull()
        } catch (refusal: co.datapipelines.typesystem.DatapipelinesException) {
            if (refusal.code !in PAGES_REFUSALS) throw refusal
            log.warn("event=auth.workspace.demo_deferred reason={} message=\"demo creation waits for a restart\"", refusal.code)
            null
        }
    }

    /**
     * Creates `demo` with no creator (`created_by` NULL — R1's system-provisioned convention)
     * and no member. It is not [WorkspaceRepository.create], which inserts a creator membership
     * in the same CTE: there is no human to make an admin of a workspace the product ships, and
     * inventing one would put a real user in a role nobody granted them.
     */
    private fun createRow(): Workspace? =
        try {
            workspaceRepository.createSystemWorkspace(DEMO_WORKSPACE_ID, DEMO_WORKSPACE, DEMO_DISPLAY_NAME).also { created ->
                auditLogger.log(event = "auth.workspace.created", details = mapOf("workspace" to DEMO_WORKSPACE, "actor" to "system"))
                log.info("Seeded the '{}' workspace", DEMO_WORKSPACE)
                // BEFORE the content, and that order is the point: the examples declare
                // `requires_datasources`, and the gate skips — silently, into an empty
                // workspace — when the datasources they name are not visible HERE. Instance
                // datasources are granted to nobody by default (D-R7), so without this the
                // shipped demo comes up empty on every deployment. See [InstanceDatasourceGrants].
                val actor = userService.systemActor().id
                val granted = instanceDatasourceGrants.grantAllTo(created.id, actor)
                log.info(
                    "event=auth.workspace.demo_datasources_granted workspace={} grants={}",
                    DEMO_WORKSPACE,
                    granted,
                )
                // Only on CREATION, and deliberately not guarded: a demo workspace that
                // silently lacks the examples the deployment configured is indistinguishable
                // from one that was seeded, so a seeding failure must fail startup loudly
                // (the [WorkspaceContentSeeder] contract). The actor is the system account
                // (auth.md §4.5) — no human created what the product ships.
                contentSeeder?.seed(created.id, actor)
            }
        } catch (_: org.springframework.dao.DuplicateKeyException) {
            // Two replicas racing a fresh database: the loser re-reads the winner's row, the
            // same catch-and-reread the bootstrap actor and the system actor use (ARCH-AUDIT M5).
            workspaceRepository.findByName(DEMO_WORKSPACE)
        }

    companion object {
        /** The B 439 workspace-scoped refusals that defer the demo's creation (#1349 A2). */
        private val PAGES_REFUSALS = setOf("page.recovery_hold", "page.unavailable")

        /** D-R11 — the one workspace the product ships. Not configurable; the owner ruled the behaviour. */
        const val DEMO_WORKSPACE = "demo"
        const val DEMO_DISPLAY_NAME = "Demo"

        /**
         * The well-known id, following the `default` workspace's convention (metadata-db
         * §4.11). Pinned rather than generated so it is deterministic across deployments and
         * greppable — and because this seeder, not the migration, is the single authority for
         * the row.
         */
        val DEMO_WORKSPACE_ID: UUID = UUID.fromString("de000000-0000-0000-0000-000000000001")
    }
}
