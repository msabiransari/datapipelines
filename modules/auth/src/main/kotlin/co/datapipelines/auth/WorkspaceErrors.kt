package co.datapipelines.auth

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_CONFLICT = 409

/**
 * The `workspace.*` error codes this module raises (design §8).
 *
 * The registry of record is [Pipeline Contract §13.12]; `PipelineErrorCodes.Workspace`
 * carries the pipeline-contract-side constants and this object mirrors them exactly —
 * the same duplication pattern as [AuthErrorCodes] vs §13.7, and drift-guarded the same
 * way: `AuthErrorSpecDriftTest` asserts this set equals the doc's §13.12 table.
 */
object WorkspaceErrorCodes {
    /** 403 — the principal is not a member of the addressed workspace (design §5.1/§7). */
    const val MEMBERSHIP_REQUIRED = "workspace.membership_required"

    /** 400 — `DP-Workspace` was sent on an API-key request; a key's workspace is pinned at issuance (D3). */
    const val HEADER_FORBIDDEN = "workspace.header_forbidden"

    /**
     * 403 — an API-key principal reached a session-only workspace action (the UI's
     * create/join/members/delete/switch). Same refusal family as [HEADER_FORBIDDEN] but
     * its own condition: the request carried no `DP-Workspace` to refuse — the CREDENTIAL
     * class is wrong, and for `switch` the stake is credential minting (a `dp_session`
     * stamped from the user's scopes), which a key must never obtain.
     */
    const val SESSION_REQUIRED = "workspace.session_required"

    /**
     * 404 — the addressed workspace does not exist **for this caller** (D-R5). Since RBAC
     * round 1 this is what a non-member gets too: "if he tries to access a resource, it
     * should return 404 since that resource technically does not exist" (the owner's words).
     * Unknown name, non-member, and deactivated-for-a-member are ONE answer, so nothing about
     * a workspace is probeable. It also refuses a promotion batch naming a workspace the
     * receiver does not have (O-4) — nothing is auto-created.
     *
     * This REPLACES [MEMBERSHIP_REQUIRED] on every path a caller-supplied name or id reaches.
     * That code survives only where no workspace was addressed at all (a principal with zero
     * memberships), because there is no name there to keep secret.
     */
    const val NOT_FOUND = "workspace.not_found"

    /**
     * 409 — the mutation would leave the workspace with no admin (design §1). Its own code
     * rather than [IN_USE]: the caller's next step is "promote somebody else first", which is
     * a different instruction from "empty the workspace first".
     */
    const val LAST_ADMIN = "workspace.last_admin"

    /**
     * 409 — the caller addressed their OWN membership (#208, owner ruling 2026-09-22): a
     * signed-in member cannot change their own role, revoke their own login-minted key or
     * remove themselves from the members list. Somebody else — another workspace admin or a
     * super admin — does that. Its own code rather than [LAST_ADMIN]: the remedy is different.
     */
    const val SELF_MEMBERSHIP = "workspace.self_membership"

    /**
     * 404 — the workspace is DEACTIVATED (D-R10). A member selecting it gets this, not a
     * distinct code: to a member a deactivated workspace and a workspace that never existed
     * must look the same, or deactivation becomes a signal. A KEY pinned to it gets
     * [AuthErrorCodes.KEY_WORKSPACE_INACTIVE] at the same 404 — the owner ruled
     * (2026-09-14) that a deactivated workspace answers not-found on every surface; the
     * code stays distinct only because the holder already knows the workspace exists and an
     * operator greps for it.
     */
    const val INACTIVE = "workspace.inactive"

    /**
     * 404 — the INVITATION addressed does not exist (113): revoked already, never created,
     * or created for another workspace. Its own code rather than [NOT_FOUND] because the
     * WORKSPACE resolved fine — the not-found thing is the invitation — and an admin probing
     * emails must not be able to reuse the workspace 404 to distinguish an existing
     * invitation from a missing workspace.
     */
    const val INVITATION_NOT_FOUND = "workspace.invitation.not_found"

    /** 400 — workspace name fails `[a-z0-9_-]+`, 1–63 (metadata-db §4.11). */
    const val NAME_INVALID = "workspace.validation.name_invalid"

    /** 409 — workspace name exists (global namespace, soft-deleted included — house rule). */
    const val DUPLICATE_NAME = "workspace.validation.duplicate_name"

    /** 409 — delete blocked: the workspace still owns non-deleted pipelines/templates/datasources (design §8). */
    const val IN_USE = "workspace.in_use"

    /** 409: a lifecycle change (create, deactivate, reactivate, delete) could not lock the workspace in time. */
    const val WRITE_BUSY = "workspace.write.busy"

    /** The full §13.12 set — the spec-drift test asserts this equals the doc. */
    val ALL: Set<String> =
        setOf(
            MEMBERSHIP_REQUIRED,
            HEADER_FORBIDDEN,
            SESSION_REQUIRED,
            NOT_FOUND,
            LAST_ADMIN,
            SELF_MEMBERSHIP,
            INACTIVE,
            INVITATION_NOT_FOUND,
            NAME_INVALID,
            DUPLICATE_NAME,
            IN_USE,
            WRITE_BUSY,
        )
}

/**
 * The addressed workspace is not one the principal belongs to (design §5.1): a
 * `DP-Workspace` switch naming a non-membership, or any workspace-scoped operation from a
 * principal with zero memberships (possible under `closed` provisioning, design §7). The
 * same code covers "unknown name" and "not a member" so the switch cannot be used to probe
 * workspace existence.
 */
class WorkspaceMembershipRequiredException(
    detail: String = "Principal is not a member of the addressed workspace",
) : AuthException(
        WorkspaceErrorCodes.MEMBERSHIP_REQUIRED,
        HTTP_FORBIDDEN,
        detail,
        "You are not a member of that workspace.",
    )

/**
 * `DP-Workspace` on an API-key request (design §5.2): the key's pinned workspace IS the
 * context, and silently ignoring the header would train agents on a lie — so it is a
 * catalogued refusal, never a quiet no-op.
 */
class WorkspaceHeaderForbiddenException :
    AuthException(
        WorkspaceErrorCodes.HEADER_FORBIDDEN,
        HTTP_BAD_REQUEST,
        "DP-Workspace is not accepted on API-key requests; the key's workspace is pinned at issuance",
        "API keys are pinned to one workspace. Remove the DP-Workspace header and try again.",
    )

/**
 * An API-key principal reached a SESSION-ONLY workspace action (025 A2): the UI's
 * create/join/members/delete/switch. `switch` is the sharp case — it MINTS a `dp_session`
 * from `scopesFor(user)`, so admitting a key there trades a read-scoped credential for an
 * author/admin session (the skeleton-key outcome D3's header refusal exists to prevent).
 * The REST surface under `/api/v1/workspaces` is the programmatic path for keys.
 */
class WorkspaceSessionRequiredException :
    AuthException(
        WorkspaceErrorCodes.SESSION_REQUIRED,
        HTTP_FORBIDDEN,
        "Workspace UI actions are session-only; an API key cannot drive them or mint a session",
        "API keys use the workspace REST API. Sign in to manage workspaces from the UI.",
    )

/**
 * The addressed workspace does not exist for this caller (D-R5): unknown name, not a member,
 * or deactivated. ONE answer for all three — the 404 rule. Super admins reach every workspace
 * (D-R8), so for them this really does mean "no such workspace".
 */
class WorkspaceNotFoundException(
    name: String,
) : AuthException(
        WorkspaceErrorCodes.NOT_FOUND,
        HTTP_NOT_FOUND,
        "Workspace '$name' not found.",
        "We couldn't find that workspace.",
        details = mapOf("workspace" to name),
    )

/**
 * The mutation would leave [name] with no admin (design §1). Refused at the service, not by a
 * constraint: "at least one admin" is a cross-row invariant a CHECK cannot state, and a
 * trigger's refusal would carry no catalogued code.
 */
class WorkspaceLastAdminException(
    name: String,
) : AuthException(
        WorkspaceErrorCodes.LAST_ADMIN,
        HTTP_CONFLICT,
        "Workspace '$name' must keep at least one admin.",
        "A workspace needs at least one admin. Give someone else the admin role first.",
        details = mapOf("workspace" to name),
    )

/**
 * The caller addressed their own membership in [name] (#208) — refused at the service on every
 * surface (REST, the members row's partial, the members row's verbs), so no path can reach it.
 */
class WorkspaceSelfMembershipException(
    name: String,
) : AuthException(
        WorkspaceErrorCodes.SELF_MEMBERSHIP,
        HTTP_CONFLICT,
        "A member cannot change their own membership in workspace '$name'.",
        "You cannot change your own role, revoke your own key or remove yourself. Ask another workspace admin.",
        details = mapOf("workspace" to name),
    )

/**
 * A super admin addressed a DEACTIVATED workspace on a path that must refuse it (D-R10).
 * Members never see this code — for them a deactivated workspace is [WorkspaceNotFoundException],
 * because deactivation must not be a signal — and keys get
 * [AuthErrorCodes.KEY_WORKSPACE_INACTIVE].
 */
class WorkspaceInactiveException(
    name: String,
) : AuthException(
        WorkspaceErrorCodes.INACTIVE,
        HTTP_NOT_FOUND,
        "Workspace '$name' is deactivated.",
        "That workspace has been deactivated.",
        details = mapOf("workspace" to name),
    )

/**
 * The INVITATION addressed does not exist (113): revoked already, never created, or
 * created for another workspace — one answer, so an admin cannot probe which emails
 * have pending invitations by watching for a different status.
 */
class WorkspaceInvitationNotFoundException(
    name: String,
    email: String,
) : AuthException(
        WorkspaceErrorCodes.INVITATION_NOT_FOUND,
        HTTP_NOT_FOUND,
        "No invitation for '$email' in workspace '$name'.",
        "There is no pending invitation for that email in this workspace.",
        details = mapOf("workspace" to name, "email" to email),
    )

/**
 * An invite whose email the §4.3 domain allowlist would refuse AT LOGIN (113 §B.1).
 * The CODE is the login path's own [AuthErrorCodes.LOGIN_DOMAIN_NOT_ALLOWED] — an
 * invitation that could never be honoured is a trap, and refusing it at invite time
 * must name the same rule the login would have refused it with — but the STATUS is
 * 400, not the login path's 403: the caller's REQUEST is the defect (they named an
 * address this deployment will never let in), and it is the API surface answering,
 * not the login flow. The §13.7 row documents the login status; this raise path's
 * status is its own (ApiExceptionHandler takes it from the exception).
 */
class InvitationDomainNotAllowedException(
    email: String,
) : AuthException(
        AuthErrorCodes.LOGIN_DOMAIN_NOT_ALLOWED,
        HTTP_BAD_REQUEST,
        "Email '$email' is outside the deployment's domain allowlist (auth.md §4.3); the invitation could never be honoured.",
        "That email's domain is not allowed on this deployment. The person could never sign in.",
        details = mapOf("email" to email),
    )

/** A workspace name outside `[a-z0-9_-]{1,63}` (metadata-db §4.11) — a 400 at the CRUD surface. */
class WorkspaceNameInvalidException(
    name: String,
) : AuthException(
        WorkspaceErrorCodes.NAME_INVALID,
        HTTP_BAD_REQUEST,
        "Workspace name '$name' does not match [a-z0-9_-]{1,63}.",
        "Workspace names use lowercase letters, digits, dashes and underscores — 1 to 63 characters.",
        details = mapOf("workspace" to name.take(MAX_ECHOED_NAME_CHARS)),
    )

/**
 * The workspace name is taken (design §8) — the global namespace, soft-deleted rows included
 * (the house "name not reusable until hard-deleted" rule, unchanged from pipelines/templates).
 */
class WorkspaceDuplicateNameException(
    name: String,
) : AuthException(
        WorkspaceErrorCodes.DUPLICATE_NAME,
        HTTP_CONFLICT,
        "A workspace named '$name' already exists.",
        "A workspace with that name already exists. Pick a different name.",
        details = mapOf("workspace" to name),
    )

/**
 * Delete blocked: the workspace still owns non-deleted content (design §8) — or a member
 * removal would orphan it ([blockedBy] names which). [counts] names what blocks, by kind.
 */
class WorkspaceInUseException(
    name: String,
    counts: Map<String, Int>,
    blockedBy: String? = null,
) : AuthException(
        WorkspaceErrorCodes.IN_USE,
        HTTP_CONFLICT,
        if (blockedBy == null) {
            "Workspace '$name' still owns non-deleted content: $counts."
        } else {
            "Workspace '$name' refuses this operation: blocked by $blockedBy."
        },
        if (blockedBy == null) {
            contentGuidance(counts)
        } else {
            "This workspace needs at least one owner. Ownership transfer is not available yet."
        },
        details =
            if (blockedBy == null) {
                mapOf("workspace" to name, "counts" to counts)
            } else {
                mapOf("workspace" to name, "blocked_by" to blockedBy)
            },
    )

/** Retained Pages content (designs, sites, content-store bindings) is preserved by deactivation, never by deletion (#1349 A3). */
private val PAGES_CONTENT = setOf("pages", "shapes", "sites", "store_bindings")

private fun contentGuidance(counts: Map<String, Int>): String =
    if (counts.keys.any { it in PAGES_CONTENT }) {
        "Deactivate this workspace to preserve its content."
    } else {
        "This workspace still has content in it. Delete its pipelines, templates and datasources first."
    }

private const val MAX_ECHOED_NAME_CHARS = 63
