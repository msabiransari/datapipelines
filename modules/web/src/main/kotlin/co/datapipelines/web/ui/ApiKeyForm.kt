package co.datapipelines.web.ui

import co.datapipelines.application.endpoints.EndpointKeyBinding
import co.datapipelines.application.endpoints.EndpointKeyService.AssociationChanges
import co.datapipelines.application.endpoints.EndpointKeyService.NamespaceWritesBlock
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.auth.ApiKeyExpiryInvalidException
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The API-key form's option lists and its one piece of arithmetic (ui-screens.md §4.18, 091).
 *
 * Extracted from both controllers because the PAGE renders the options and the PARTIAL has to
 * validate what comes back, and the two must agree on the answer. A select whose values the
 * server does not recognise is the classic form defect: it looks right until someone picks the
 * last option.
 *
 * Everything here is a pure function of its arguments — [resolveExpiry] takes `now` — so the
 * matrix is a table test with no clock and no Spring.
 */
object ApiKeyForm {
    /**
     * One kind, as the form's radio cards present it (owner ruling, 091): what it IS, in a
     * sentence, rather than an enum name a reader has to already understand.
     *
     * Since 179 (D16) the form offered no `mcp` choice; keys v2 (A13–A15) brings the kind BACK
     * as the page's own creation path — the login mint is retired, and the Keys page is the ONE
     * creation path for every kind. An `mcp` card carries [roles]: the roles the SUBSET RULE
     * (A14) allows this caller to give, starting at author — empty means the caller cannot
     * create an `mcp` key at all and gets no card.
     */
    data class KindChoice(
        val wire: String,
        val label: String,
        val summary: String,
        val takesBindings: Boolean,
        /** The role choices for an `mcp` key; empty for every other kind, whose role is fixed. */
        val roles: List<RoleChoice> = emptyList(),
    )

    /** One role option on the `mcp` card — the wire value posts, the label reads (A5). */
    data class RoleChoice(
        val wire: String,
        val label: String,
    )

    /** One expiry preset. [days] is null for both "never" and "custom" — see [resolveExpiry]. */
    data class ExpiryChoice(
        val wire: String,
        val label: String,
        val days: Long?,
    )

    /** The presets, in the order the select renders them. */
    val EXPIRY_CHOICES: List<ExpiryChoice> =
        listOf(
            ExpiryChoice(NEVER, "Never", null),
            ExpiryChoice("1", "1 day", 1),
            ExpiryChoice("7", "7 days", 7),
            ExpiryChoice("30", "30 days", 30),
            ExpiryChoice("90", "90 days", 90),
            ExpiryChoice(CUSTOM, "Custom date…", null),
        )

    /**
     * The kinds this caller may mint, and the roles each offers:
     *
     * - an `mcp` card when [mcpRoles] is non-empty — exactly [RolePermissions.offerable]'s
     *   answer for this caller's permissions in this workspace (A14; the service re-checks);
     * - an `endpoint` card when [mayCreateApiKeys] (`api_key.create`) — the server check is the
     *   guard, and rendering an option the server will refuse is a worse answer than not
     *   rendering it;
     * - a `server` card when [isSuperAdmin] (`server_key.create`);
     * - a `dashboard` card (L5) under the same [mayCreateApiKeys] floor — the lane's decision:
     *   a dashboard key is a transport key like the endpoint key, minted by the same holders.
     *   It takes NO bindings at create (they are `dashboard.key.bind`'s verb, edited on the
     *   key's card), so a hand-crafted create carrying any is refused by the service.
     */
    fun kindChoices(
        mcpRoles: List<WorkspaceRole>,
        mayCreateApiKeys: Boolean,
        isSuperAdmin: Boolean,
    ): List<KindChoice> =
        listOfNotNull(
            KindChoice(
                wire = ApiKeyKind.MCP.wire,
                label = "MCP key",
                summary =
                    "Connects an AI agent to this workspace over the MCP surface. It acts as its own identity with the " +
                        "role you pick below — the role decides what the agent may do. It reaches /mcp and nothing else.",
                takesBindings = false,
                roles = mcpRoles.map { RoleChoice(KeyRole.ofMemberRole(it)!!.wire, it.label) },
            ).takeIf { mcpRoles.isNotEmpty() },
            KindChoice(
                wire = ApiKeyKind.ENDPOINT.wire,
                label = "API key",
                summary =
                    "Calls the published endpoints it is associated with, and reads the runs it started — " +
                        "nothing else. It acts as its own identity with the api caller role; the paths you bind " +
                        "it to are its whole reach.",
                takesBindings = true,
            ).takeIf { mayCreateApiKeys },
            KindChoice(
                wire = ApiKeyKind.SERVER.wire,
                label = "Server key",
                summary =
                    "The credential another deployment presents to promote into this one. The promotion " +
                        "receiver role, no bindings — it opens the promotion routes and nothing else.",
                takesBindings = false,
            ).takeIf { isSuperAdmin },
            KindChoice(
                wire = ApiKeyKind.DASHBOARD.wire,
                label = "Dashboard key",
                summary =
                    "Serves your dashboards to an external application through its backend: the folders you " +
                        "bind it to (on its card, after creating) are the dashboards it may render and refresh — " +
                        "nothing else. An unbound key serves nothing.",
                takesBindings = false,
            ).takeIf { mayCreateApiKeys },
        )

    /**
     * The binding picker's nodes, derived from the workspace's published endpoint patterns.
     *
     * **Only literal prefixes are offered, and that is a correctness rule, not tidiness.**
     * `EndpointAuthorizer` walks the ancestors of the CONCRETE request path (`/nyc/revenue/Manhattan`),
     * so a binding at a node containing a `{variable}` segment could never match any request —
     * it would be a checkbox that authorises nothing. For `/nyc/revenue/{borough}` the offered
     * nodes are therefore `/nyc` and `/nyc/revenue`, and binding the latter covers every borough.
     *
     * The root `/` is always offered and always first: binding there authorises the whole tree,
     * which is a real operator intent, and it is legal as a binding though never as an endpoint.
     */
    fun bindingNodes(publishedPatterns: Collection<String>): List<String> {
        val nodes = sortedSetOf<String>()
        publishedPatterns.forEach { pattern ->
            val segments = pattern.trim('/').split('/').filter { it.isNotEmpty() }
            val literal = segments.takeWhile { !it.startsWith("{") }
            for (depth in 1..literal.size) {
                nodes += "/" + literal.take(depth).joinToString("/")
            }
        }
        return listOf(ROOT) + nodes
    }

    /**
     * One GET node of a key's association editor (#1137): the union of the picker's [bindingNodes] and the key's own
     * GET bindings, so a node the key is bound at stays editable after its last route is gone (the retained parent,
     * owner ruling). [block] is why the namespace-writes box may not be ticked here (null: it may); a stored marker is
     * always clearable, so its box stays editable whatever [block] says.
     */
    data class AssociationNode(
        val path: String,
        val bound: Boolean,
        val marked: Boolean,
        /** Bound, but no published route lies at or below it any more — the picker alone would not offer it. */
        val retained: Boolean,
        val block: NamespaceWritesBlock?,
    ) {
        /** The picker's spelling: the root reads as the whole-tree wildcard. */
        val label: String get() = if (path == ROOT) "/** (everything)" else "$path/**"

        /** The box posts (`namespaceWritesOffered`) only when the save may change it: a stored marker, or an allowed one. */
        val markerEditable: Boolean get() = marked || block == null

        /** The node's own explanation; the key-wide ones (authoring off, managed key) are [editorNote]'s, said once. */
        val markerNote: String?
            get() =
                when {
                    block == null -> null
                    marked && block == NamespaceWritesBlock.AUTHORING_DISABLED -> "Suspended while authoring is off. You can clear it."
                    marked -> "No published route lies under this path, so it admits nothing now. You can clear it."
                    block == NamespaceWritesBlock.NO_PUBLISHED_ROUTE -> "Publish a route at or below this path to allow this."
                    else -> null
                }
    }

    /**
     * The key's editor nodes (#1137): [pickerNodes] (root first, then sorted) plus every GET path the key is bound at
     * that the picker no longer offers, each with its stored marker and [blocks]' answer. Mutation grants are not
     * nodes — they keep their own route checkboxes ([methodRoutes]).
     */
    fun associationNodes(
        pickerNodes: List<String>,
        current: List<EndpointKeyBinding>,
        blocks: Map<String, NamespaceWritesBlock>,
    ): List<AssociationNode> {
        val get = current.filter { it.method == EndpointMethod.GET }.associateBy { it.pathPrefix }
        val offered = pickerNodes.toSet()
        val paths = (listOf(ROOT) + (offered + get.keys - ROOT).sorted()).filter { it in offered || it in get }
        return paths.map { path ->
            AssociationNode(
                path = path,
                bound = path in get,
                marked = get[path]?.allowNamespaceWrites ?: false,
                retained = path !in offered,
                block = blocks[path],
            )
        }
    }

    /** Why no box of this key's editor may be ticked — said once per key; null when the nodes decide one by one. */
    fun editorNote(nodes: List<AssociationNode>): String? =
        when {
            nodes.any { it.block == NamespaceWritesBlock.AUTHORING_DISABLED } -> {
                "Namespace writes cannot be allowed on this deployment: authoring is disabled here. A stored one is " +
                    "suspended and can still be cleared."
            }

            nodes.any { it.block == NamespaceWritesBlock.MANAGED_KEY } -> {
                "This key is managed by the deployment (the demo's public read key) and is never allowed namespace writes."
            }

            else -> {
                null
            }
        }

    /**
     * What one association form posted (#1137), as parsed values. [offered] is every GET node the form rendered
     * (`bindingsOffered`) — null for a form drawn before #1137, which offered no such field; [markersOffered] the nodes
     * whose namespace-writes box was editable, [markers] the ticked ones; [grantsOffered] and [grants] #1040's routes.
     *
     * The three DRAWN sets (#1137 round 2) are the boxes the server drew CHECKED: [drawn] (`bindingsDrawn`, the node
     * boxes), [markersDrawn] (`namespaceWritesDrawn`) and [grantsDrawn] (`grantsDrawn`). Beside the submitted sets they
     * tell a box the administrator changed from one replayed as drawn. A form with [offered] and no drawn field reads as
     * "nothing was drawn checked".
     */
    data class AssociationForm(
        val selected: Set<String>,
        val offered: Set<String>?,
        val markersOffered: Set<String> = emptySet(),
        val markers: Set<String> = emptySet(),
        val grants: Set<Pair<EndpointMethod, String>> = emptySet(),
        val grantsOffered: Set<Pair<EndpointMethod, String>> = emptySet(),
        val drawn: Set<String> = emptySet(),
        val markersDrawn: Set<String> = emptySet(),
        val grantsDrawn: Set<Pair<EndpointMethod, String>> = emptySet(),
    )

    /**
     * One save of [form] against the key's [current] rows (read inside the save's transaction), as the writes it needs
     * (#1137; the form table of the brief).
     *
     * A form that posts `bindingsOffered` writes ONLY THE BOXES THE ADMINISTRATOR CHANGED: a box whose drawn and
     * submitted values are equal writes nothing, whatever is stored now, so a change made elsewhere after the page was
     * drawn is kept. One rule for the three kinds of box:
     *
     * - a node drawn unticked and submitted ticked is bound, unless it is bound already; one drawn ticked and submitted
     *   unticked is REMOVED (its marker goes with its row, its writes box is ignored), unless it is absent already;
     * - a writes box drawn unchecked and submitted checked is enabled, unless the marker is set already (the service's
     *   refusals apply, and an enable on a node whose row was removed elsewhere creates the row, as REST does); one
     *   drawn checked and submitted unchecked is cleared, unless it is clear already;
     * - an exact grant drawn unticked and submitted ticked is added, unless held already; one drawn ticked and submitted
     *   unticked is removed, unless absent already.
     *
     * The nodes are the posted `bindingsOffered` cut to what this server would render (the picker's [pickerNodes] plus
     * the key's own GET paths); a drawn value outside its offered set is ignored. A checked writes box outside the
     * editable set, or on a node neither submitted ticked nor removed, is refused `400 endpoint.path_invalid` before
     * anything is written. Whether a marker may be SET is the service's check.
     *
     * A form drawn before #1137 (no `bindingsOffered`) keeps round 1's rule: GET changes within the picker's nodes, the
     * submitted set against the stored rows, and #1040's grant delta over the offered routes.
     */
    fun planAssociations(
        form: AssociationForm,
        pickerNodes: Collection<String>,
        current: List<EndpointKeyBinding>,
    ): AssociationChanges {
        val stored = StoredAssociations.of(current)
        val offered = form.offered ?: return planOlderForm(form, pickerNodes.toSet(), stored)
        return planDrawnForm(form, offered intersect (pickerNodes.toSet() + stored.bound), stored)
    }

    /** The key's stored rows as the planner compares them: GET nodes bound and marked, and its exact grants. */
    private data class StoredAssociations(
        val bound: Set<String>,
        val marked: Set<String>,
        val grants: Set<Pair<EndpointMethod, String>>,
    ) {
        companion object {
            fun of(current: List<EndpointKeyBinding>): StoredAssociations {
                val get = current.filter { it.method == EndpointMethod.GET }
                return StoredAssociations(
                    bound = get.map { it.pathPrefix }.toSet(),
                    marked = get.filter { it.allowNamespaceWrites }.map { it.pathPrefix }.toSet(),
                    grants = current.filter { it.method.isMutation }.map { it.method to it.pathPrefix }.toSet(),
                )
            }
        }
    }

    /** A form with `bindingsOffered`: each box writes only its own change, drawn against submitted. */
    private fun planDrawnForm(
        form: AssociationForm,
        offered: Set<String>,
        stored: StoredAssociations,
    ): AssociationChanges {
        val selected = form.selected intersect offered
        val drawn = form.drawn intersect offered
        val removed = drawn - selected
        val markersOffered = (form.markersOffered intersect offered) - removed
        val markers = form.markers - removed
        requireMarkersInForm(markers, markersOffered, selected)
        val markersDrawn = form.markersDrawn intersect markersOffered
        val wantedGrants = form.grants intersect form.grantsOffered
        val grantsDrawn = form.grantsDrawn intersect form.grantsOffered
        return AssociationChanges(
            bindGet = (selected - drawn) - stored.bound,
            markOn = (markers - markersDrawn) - stored.marked,
            markOff = (markersDrawn - markers) intersect stored.marked,
            unbindGet = removed intersect stored.bound,
            grantAdd = (wantedGrants - grantsDrawn) - stored.grants,
            grantRemove = (grantsDrawn - wantedGrants) intersect stored.grants,
        )
    }

    /**
     * A form drawn before #1137 (no `bindingsOffered`): round 1's rule, unchanged — GET changes within the picker's
     * nodes (a node bound but never shown is never unbound), the submitted set against the stored rows, and the #1040
     * grant delta over the OFFERED routes only.
     */
    private fun planOlderForm(
        form: AssociationForm,
        picker: Set<String>,
        stored: StoredAssociations,
    ): AssociationChanges {
        val selected = form.selected intersect picker
        val removed = (stored.bound intersect picker) - selected
        val markersOffered = (form.markersOffered intersect picker) - removed
        val markers = form.markers - removed
        requireMarkersInForm(markers, markersOffered, selected)
        val wantedGrants = form.grants intersect form.grantsOffered
        val currentGrants = stored.grants intersect form.grantsOffered
        return AssociationChanges(
            bindGet = selected - stored.bound,
            markOn = markers - stored.marked,
            markOff = (markersOffered - markers) intersect stored.marked,
            unbindGet = removed,
            grantAdd = wantedGrants - currentGrants,
            grantRemove = currentGrants - wantedGrants,
        )
    }

    /** A checked writes box must be editable and ride a node kept ticked — else `400 endpoint.path_invalid`. */
    private fun requireMarkersInForm(
        markers: Set<String>,
        markersOffered: Set<String>,
        selected: Set<String>,
    ) {
        markers.firstOrNull { it !in markersOffered || it !in selected }?.let { throw markerOutsideForm(it) }
    }

    private fun markerOutsideForm(path: String) =
        DatapipelinesException(
            code = PipelineErrorCodes.Endpoint.PATH_INVALID,
            message =
                "Namespace writes can be allowed only on an association this form offered and keeps: tick the path " +
                    "itself as well, or reload the page.",
            details = mapOf("path_prefix" to path.take(MAX_ECHOED_GRANT_CHARS)),
        )

    /**
     * #1040 — the method-grant picker's routes: every published POST, PUT or DELETE route of the workspace as
     * `METHOD /pattern` — the same spelling the key's card shows a grant in — sorted by path, then method. A mutation
     * grant names exactly one route (published-mutation-apis §2), so the picker offers routes, never tree nodes, and a
     * GET route is never here (its grant is a node of the tree above).
     */
    fun methodRoutes(routes: Collection<Pair<EndpointMethod, String>>): List<String> =
        routes
            .filter { (method, _) -> method.isMutation }
            .sortedWith(compareBy({ it.second }, { it.first.ordinal }))
            .map { (method, path) -> "${method.name} $path" }
            .distinct()

    /**
     * One posted `METHOD /pattern` grant value as (method, path), refusing anything else — a GET, an unknown method or
     * a value without a path — as `endpoint.method_invalid`: the form only ever posts what [methodRoutes] rendered, so
     * anything else is hand-crafted and is refused rather than reinterpreted. Whether the route exists in the caller's
     * workspace is `EndpointKeyService.bind`'s check.
     */
    fun parseGrant(raw: String): Pair<EndpointMethod, String> {
        val (method, path) = raw.trim().split(' ', limit = 2).let { it.first() to it.getOrNull(1)?.trim().orEmpty() }
        val parsed = EndpointMethod.of(method)?.takeIf { it.isMutation && path.isNotEmpty() }
        return (parsed ?: throw invalidGrant(raw)) to path
    }

    private fun invalidGrant(raw: String) =
        DatapipelinesException(
            code = PipelineErrorCodes.Endpoint.METHOD_INVALID,
            message = "A method grant is 'POST /path', 'PUT /path' or 'DELETE /path' naming one published route.",
            details = mapOf("grant" to raw.take(MAX_ECHOED_GRANT_CHARS)),
        )

    private const val MAX_ECHOED_GRANT_CHARS = 300

    /**
     * The dashboard binding picker's folders (L5), derived from the workspace's dashboard FQN
     * names — `bindingNodes`' twin for the NAME space: every folder prefix of every dashboard
     * (a name's own spelling included — a folder may share a dashboard's name, the endpoint
     * tree's rule), rendered without a leading slash because dashboard names have none. The
     * root `/` is always offered and always first: binding there authorises the workspace's
     * whole dashboard tree.
     *
     * The posted values are validated server-side by `DashboardKeyService` (the grammar and the
     * #191 rule) — the picker is convenience, the service is the guard, the same split as the
     * endpoint picker's.
     */
    fun dashboardFolders(dashboardNames: Collection<String>): List<String> {
        val folders = sortedSetOf<String>()
        dashboardNames.forEach { name ->
            val segments = name.trim('/').split('/').filter { it.isNotEmpty() }
            for (depth in 1..segments.size) {
                folders += segments.take(depth).joinToString("/")
            }
        }
        return listOf(ROOT) + folders
    }

    /**
     * The form's expiry, as an instant — or null for "never".
     *
     * A preset is N days from [now]. `custom` takes a `yyyy-MM-dd` date and resolves to the END
     * of that day in UTC (the start of the next), because a human who types a date means "valid
     * through that day", and resolving to its 00:00 would expire the key before the day it names.
     *
     * Every rejection is an [ApiKeyExpiryInvalidException] with a stable `reason`, including an
     * expiry already in the past: minting a key that is dead on arrival is never what was meant,
     * and the alternative — silently clamping to "never" — would hand out a credential BROADER
     * than the one asked for.
     */
    fun resolveExpiry(
        wire: String?,
        customDate: String?,
        now: Instant,
    ): Instant? {
        val chosen = wire?.trim().orEmpty().ifEmpty { NEVER }
        if (chosen == NEVER) return null
        if (chosen == CUSTOM) return resolveCustom(customDate, now)
        val preset =
            EXPIRY_CHOICES.firstOrNull { it.wire == chosen && it.days != null }
                ?: throw ApiKeyExpiryInvalidException("unknown_preset", chosen)
        return now.plusSeconds(checkNotNull(preset.days) * SECONDS_PER_DAY)
    }

    private fun resolveCustom(
        rawDate: String?,
        now: Instant,
    ): Instant {
        val raw = rawDate?.trim().orEmpty()
        // `runCatching`, not a try/catch: the parse failure carries nothing the refusal needs —
        // the offending value is already echoed in `details.value` — and an exception chained
        // into a 400 an operator reads would only add noise.
        val parsed = if (raw.isEmpty()) null else runCatching { LocalDate.parse(raw) }.getOrNull()
        val instant = parsed?.plusDays(1)?.atStartOfDay(ZoneOffset.UTC)?.toInstant()
        customFailure(raw, parsed, instant, now)?.let { reason ->
            throw ApiKeyExpiryInvalidException(reason, raw.ifEmpty { null })
        }
        return checkNotNull(instant)
    }

    /** Which of the three ways a custom date can be unusable, or null when it is fine. */
    private fun customFailure(
        raw: String,
        parsed: LocalDate?,
        instant: Instant?,
        now: Instant,
    ): String? =
        when {
            raw.isEmpty() -> "date_missing"
            parsed == null -> "date_unparseable"
            instant == null || !instant.isAfter(now) -> "date_in_past"
            else -> null
        }

    /** The wire value for "no expiry" — the default when the form sends nothing at all. */
    const val NEVER = "never"

    /** The wire value that turns the date input on. */
    const val CUSTOM = "custom"

    /** The whole-tree binding node (§7.7: legal as a binding, never as an endpoint). */
    const val ROOT = "/"

    private const val SECONDS_PER_DAY = 86_400L
}
