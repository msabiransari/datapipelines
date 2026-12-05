package co.datapipelines.web.ui

import co.datapipelines.application.endpoints.EndpointKeyService.NamespaceWritesBlock
import co.datapipelines.auth.ApiKeyExpiryInvalidException
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.RolePermissions
import co.datapipelines.auth.WorkspaceRole
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.time.Instant

/**
 * 091 — the API-key form's option tables and its expiry arithmetic.
 *
 * The class exists because the PAGE renders these options and the PARTIAL validates what comes
 * back, and a select whose values the server does not recognise is the classic form defect: it
 * looks right until someone picks the last option. Every case below is therefore a statement
 * about BOTH sides at once.
 */
class ApiKeyFormTest {
    private val now = Instant.parse("2026-09-08T12:00:00Z")

    @Test
    fun `every rendered expiry option resolves - the select cannot offer what the server refuses`() {
        // The whole point of one table: iterate the rendered options and resolve each. A new
        // option added to EXPIRY_CHOICES without a resolution rule fails here, not in a modal.
        assertAll(
            ApiKeyForm.EXPIRY_CHOICES.map { choice ->
                {
                    withClue(choice.wire) {
                        val resolved = ApiKeyForm.resolveExpiry(choice.wire, "2026-12-01", now)
                        // "never" is the one option that legitimately resolves to no expiry.
                        (resolved == null) shouldBe (choice.wire == ApiKeyForm.NEVER)
                    }
                }
            },
        )
    }

    @Test
    fun `a preset is N days from now, and an absent value means never`() {
        assertAll(
            { ApiKeyForm.resolveExpiry("1", null, now) shouldBe Instant.parse("2026-09-09T12:00:00Z") },
            { ApiKeyForm.resolveExpiry("7", null, now) shouldBe Instant.parse("2026-09-15T12:00:00Z") },
            { ApiKeyForm.resolveExpiry("30", null, now) shouldBe Instant.parse("2026-10-08T12:00:00Z") },
            { ApiKeyForm.resolveExpiry("90", null, now) shouldBe Instant.parse("2026-12-07T12:00:00Z") },
            // A form that posts nothing at all means "never" — the pre-091 default, so an old
            // client or a scripted POST keeps meaning exactly what it meant.
            { ApiKeyForm.resolveExpiry(null, null, now) shouldBe null },
            { ApiKeyForm.resolveExpiry("", null, now) shouldBe null },
            { ApiKeyForm.resolveExpiry("never", null, now) shouldBe null },
        )
    }

    @Test
    fun `a custom date expires at the END of the day it names`() {
        // A human typing 2026-12-01 means "valid through that day". Resolving to its 00:00
        // would expire the key before the day it names — off by a whole day, in the direction
        // that breaks an agent at midnight.
        ApiKeyForm.resolveExpiry("custom", "2026-12-01", now) shouldBe Instant.parse("2026-12-02T00:00:00Z")
    }

    @Test
    fun `every bad expiry is a catalogued 400 with a reason, never a silently unexpiring key`() {
        // The failure mode this rules out: refusing by falling back to "never" would hand out a
        // credential BROADER than the one asked for, which is the wrong way to fail.
        assertAll(
            { reasonFor { ApiKeyForm.resolveExpiry("3000", null, now) } shouldBe "unknown_preset" },
            { reasonFor { ApiKeyForm.resolveExpiry("custom", null, now) } shouldBe "date_missing" },
            { reasonFor { ApiKeyForm.resolveExpiry("custom", "", now) } shouldBe "date_missing" },
            { reasonFor { ApiKeyForm.resolveExpiry("custom", "next tuesday", now) } shouldBe "date_unparseable" },
            { reasonFor { ApiKeyForm.resolveExpiry("custom", "2026-13-45", now) } shouldBe "date_unparseable" },
            { reasonFor { ApiKeyForm.resolveExpiry("custom", "2020-01-01", now) } shouldBe "date_in_past" },
            // TODAY is not in the past: it resolves to the end of today, which is still ahead.
            { ApiKeyForm.resolveExpiry("custom", "2026-09-08", now) shouldBe Instant.parse("2026-09-09T00:00:00Z") },
        )
    }

    @Test
    fun `the offending value is echoed back, truncated, and only from the caller's own input`() {
        val refused = shouldThrow<ApiKeyExpiryInvalidException> { ApiKeyForm.resolveExpiry("custom", "nope", now) }

        refused.details["reason"] shouldBe "date_unparseable"
        refused.details["value"] shouldBe "nope"
        refused.status shouldBe 400
    }

    @Test
    fun `the cards follow the caller's permissions - the mcp roles are offerable's answer (A14)`() {
        assertAll(
            // An author: the mcp card with `author` only, no endpoint/server cards.
            {
                val choices = ApiKeyForm.kindChoices(listOf(WorkspaceRole.AUTHOR), mayCreateApiKeys = false, isSuperAdmin = false)
                choices.map { it.wire } shouldBe listOf("mcp")
                choices.single().roles.map { it.wire } shouldBe listOf("author")
            },
            // A workspace admin: every mcp role, the endpoint card, the dashboard card (L5 — the
            // same api_key.create floor), no server card.
            {
                val choices =
                    ApiKeyForm.kindChoices(
                        RolePermissions.KEY_OFFERABLE,
                        mayCreateApiKeys = true,
                        isSuperAdmin = false,
                    )
                choices.map { it.wire } shouldBe listOf("mcp", "endpoint", "dashboard")
                choices.first().roles.map { it.wire } shouldBe listOf("author", "promoter", "workspace_admin")
            },
            // A super admin sees the server card too.
            {
                val choices =
                    ApiKeyForm.kindChoices(RolePermissions.KEY_OFFERABLE, mayCreateApiKeys = true, isSuperAdmin = true)
                choices.map { it.wire } shouldBe listOf("mcp", "endpoint", "server", "dashboard")
            },
            // A viewer: no create permission, no mcp card at all (A15 — no card, never an empty choice).
            {
                ApiKeyForm.kindChoices(emptyList(), mayCreateApiKeys = false, isSuperAdmin = false).shouldBeEmpty()
            },
        )
    }

    @Test
    fun `each kind declares which fields it takes, and the answers match the service's rules`() {
        val byWire =
            ApiKeyForm.kindChoices(RolePermissions.KEY_OFFERABLE, mayCreateApiKeys = true, isSuperAdmin = true).associateBy { it.wire }

        assertAll(
            { byWire.getValue(ApiKeyKind.MCP.wire).takesBindings shouldBe false },
            { byWire.getValue(ApiKeyKind.ENDPOINT.wire).takesBindings shouldBe true },
            { byWire.getValue(ApiKeyKind.SERVER.wire).takesBindings shouldBe false },
            // The same statement the issuance service makes, from the other side: every kind
            // the form offers acts as its own identity (keys v2 A13) — and the form offers
            // every kind there is, because the Keys page is the ONE creation path (A15).
            { byWire.keys shouldBe ApiKeyKind.IDENTITY_KINDS.map { it.wire }.toSet() },
        )
    }

    @Test
    fun `the kinds are labelled for a person - MCP key, API key, Server key (A19, D17)`() {
        val byWire =
            ApiKeyForm.kindChoices(RolePermissions.KEY_OFFERABLE, mayCreateApiKeys = true, isSuperAdmin = true).associateBy { it.wire }
        byWire.getValue("mcp").label shouldBe "MCP key"
        byWire.getValue("endpoint").label shouldBe "API key"
        byWire.getValue("server").label shouldBe "Server key"
    }

    @Test
    fun `binding nodes are the literal prefixes, the root, and nothing with a variable in it`() {
        val nodes =
            ApiKeyForm.bindingNodes(
                listOf("/nyc/mobility/briefing", "/nyc/revenue/{borough}", "/lending"),
            )

        assertAll(
            { nodes.first() shouldBe "/" },
            { nodes shouldBe listOf("/", "/lending", "/nyc", "/nyc/mobility", "/nyc/mobility/briefing", "/nyc/revenue") },
            // The rule that makes this correct rather than tidy: EndpointAuthorizer walks the
            // ancestors of the CONCRETE request path, so a node containing `{borough}` could
            // never match a request and would be a checkbox that authorises nothing.
            { withClue("a variable node was offered") { nodes.none { it.contains("{") } shouldBe true } },
        )
    }

    @Test
    fun `a deployment with no published endpoints still offers the whole tree`() {
        // Binding at `/` is a real operator intent (authorise everything, publish later) and is
        // legal as a binding though never as an endpoint.
        ApiKeyForm.bindingNodes(emptyList()) shouldBe listOf("/")
    }

    // ------------------------------------------------------------------ #1137 namespace writes

    @Test
    fun `editor nodes are the picker's plus the key's retained GET paths, root first, each with its stored marker`() {
        val nodes =
            ApiKeyForm.associationNodes(
                listOf("/", "/nyc", "/nyc/v1"),
                listOf(
                    getBinding("/school/v1", marked = true),
                    getBinding("/nyc"),
                    co.datapipelines.application.endpoints.EndpointKeyBinding(
                        "/nyc/v1/pay",
                        "dpk_1",
                        workspace,
                        workspace,
                        now,
                        co.datapipelines.application.endpoints.EndpointMethod.POST,
                        workspace,
                    ),
                ),
                mapOf("/school/v1" to NamespaceWritesBlock.NO_PUBLISHED_ROUTE),
            )

        nodes.map { listOf(it.path, it.bound, it.marked, it.retained, it.markerEditable) } shouldBe
            listOf(
                listOf("/", false, false, false, true),
                listOf("/nyc", true, false, false, true),
                listOf("/nyc/v1", false, false, false, true),
                // A mutation grant is never a node; the retained parent is, its marker editable because it is stored.
                listOf("/school/v1", true, true, true, true),
            )
        nodes.last().markerNote shouldBe "No published route lies under this path, so it admits nothing now. You can clear it."
    }

    @Test
    fun `each block explains itself - per node for an empty parent, once per key for authoring off or a managed key`() {
        fun node(
            block: NamespaceWritesBlock?,
            marked: Boolean = false,
        ) = ApiKeyForm.AssociationNode("/x", bound = true, marked = marked, retained = false, block = block)

        assertAll(
            { node(null).markerEditable shouldBe true },
            { node(NamespaceWritesBlock.NO_PUBLISHED_ROUTE).markerEditable shouldBe false },
            { node(NamespaceWritesBlock.NO_PUBLISHED_ROUTE).markerNote shouldBe "Publish a route at or below this path to allow this." },
            { node(NamespaceWritesBlock.AUTHORING_DISABLED).markerNote shouldBe null },
            { node(NamespaceWritesBlock.AUTHORING_DISABLED, marked = true).markerEditable shouldBe true },
            {
                node(NamespaceWritesBlock.AUTHORING_DISABLED, marked = true).markerNote shouldBe
                    "Suspended while authoring is off. You can clear it."
            },
            { ApiKeyForm.editorNote(listOf(node(null))) shouldBe null },
            { ApiKeyForm.editorNote(listOf(node(NamespaceWritesBlock.AUTHORING_DISABLED)))!! shouldContain "authoring is disabled" },
            { ApiKeyForm.editorNote(listOf(node(NamespaceWritesBlock.MANAGED_KEY)))!! shouldContain "managed by the deployment" },
        )
    }

    @Test
    fun `a pre-1137 form changes GET nodes only within the picker and writes no marker`() {
        val changes =
            ApiKeyForm.planAssociations(
                ApiKeyForm.AssociationForm(selected = setOf("/nyc", "/lending", "/forged"), offered = null),
                listOf("/", "/nyc", "/lending"),
                listOf(getBinding("/old", marked = true), getBinding("/")),
            )

        changes shouldBe
            co.datapipelines.application.endpoints.EndpointKeyService.AssociationChanges(
                bindGet = setOf("/nyc", "/lending"),
                unbindGet = setOf("/"),
            )
    }

    @Test
    fun `a posted bindingsOffered is cut to what this server would render`() {
        // "/elsewhere" is neither a picker node nor bound: a forged offer, so neither added nor a reason to refuse.
        val changes =
            ApiKeyForm.planAssociations(
                ApiKeyForm.AssociationForm(
                    selected = setOf("/elsewhere"),
                    offered = setOf("/", "/old", "/elsewhere"),
                    drawn = setOf("/old", "/elsewhere"),
                ),
                listOf("/"),
                listOf(getBinding("/old")),
            )

        changes.bindGet shouldBe emptySet()
        changes.unbindGet shouldBe setOf("/old")
    }

    // ------------------------------------------------------------------ #1137 round 2: drawn against submitted
    // "Stale" means the drawn fields describe an earlier state than the stored rows: the editor was drawn, then the
    // state changed elsewhere (REST, another administrator), then this form was saved with one unrelated change.

    @Test
    fun `stale - writes allowed elsewhere after the drawing are kept by an unrelated save`() {
        // Drawn: /nyc bound, its writes box unchecked. Stored now: /nyc marked. The save ticks /lending only.
        val changes =
            planStale(
                stored = listOf(getBinding("/nyc", marked = true)),
                form = drawnForm(selected = setOf("/nyc", "/lending"), drawn = setOf("/nyc")),
            )

        assertAll(
            { changes.markOff shouldBe emptySet() },
            { changes.markOn shouldBe emptySet() },
            { changes.bindGet shouldBe setOf("/lending") },
        )
    }

    @Test
    fun `stale - writes cleared elsewhere after the drawing are not restored by an unrelated save`() {
        // Drawn: /nyc bound and marked. Stored now: /nyc unmarked. The save ticks /lending only.
        val changes =
            planStale(
                stored = listOf(getBinding("/nyc")),
                form =
                    drawnForm(
                        selected = setOf("/nyc", "/lending"),
                        drawn = setOf("/nyc"),
                        markers = setOf("/nyc"),
                        markersDrawn = setOf("/nyc"),
                    ),
            )

        assertAll(
            { changes.markOn shouldBe emptySet() },
            { changes.markOff shouldBe emptySet() },
            { changes.bindGet shouldBe setOf("/lending") },
        )
    }

    @Test
    fun `stale - a node bound and marked elsewhere after the drawing is not removed by an unrelated save`() {
        // Drawn: /nyc not bound. Stored now: /nyc bound and marked. The save ticks /lending only; /nyc posts unticked.
        val changes =
            planStale(
                stored = listOf(getBinding("/nyc", marked = true)),
                form = drawnForm(selected = setOf("/lending"), drawn = emptySet()),
            )

        assertAll(
            { changes.unbindGet shouldBe emptySet() },
            { changes.markOff shouldBe emptySet() },
            { changes.bindGet shouldBe setOf("/lending") },
        )
    }

    @Test
    fun `stale - a node removed elsewhere after the drawing is neither bound nor marked again by an unrelated save`() {
        // Drawn: /nyc bound and marked. Stored now: nothing. The save ticks one exact grant only.
        val changes =
            planStale(
                stored = emptyList(),
                form =
                    drawnForm(
                        selected = setOf("/nyc"),
                        drawn = setOf("/nyc"),
                        markers = setOf("/nyc"),
                        markersDrawn = setOf("/nyc"),
                        grants = setOf(POST_X),
                    ),
            )

        assertAll(
            { changes.bindGet shouldBe emptySet() },
            { changes.markOn shouldBe emptySet() },
            { changes.grantAdd shouldBe setOf(POST_X) },
        )
    }

    @Test
    fun `stale - a grant added elsewhere is kept, and a grant removed elsewhere is not added again`() {
        val added =
            planStale(
                stored = listOf(getBinding("/nyc"), grantBinding(POST_X)),
                form = drawnForm(selected = setOf("/nyc", "/lending"), drawn = setOf("/nyc")),
            )
        val removed =
            planStale(
                stored = listOf(getBinding("/nyc")),
                form =
                    drawnForm(
                        selected = setOf("/nyc", "/lending"),
                        drawn = setOf("/nyc"),
                        grants = setOf(POST_X),
                        grantsDrawn = setOf(POST_X),
                    ),
            )

        assertAll(
            { withClue("grant added elsewhere") { added.grantRemove shouldBe emptySet() } },
            { withClue("grant removed elsewhere") { removed.grantAdd shouldBe emptySet() } },
        )
    }

    @Test
    fun `every explicit change still plans its one write, and an explicit change already stored plans none`() {
        val nyc = getBinding("/nyc")
        val nycMarked = getBinding("/nyc", marked = true)
        val grant = grantBinding(POST_X)
        // Name → (the form, the stored rows the change is real against, the stored rows it is already true of, the write).
        val lending = getBinding("/lending")
        val keepNyc = setOf("/nyc")
        val cases =
            listOf(
                ExplicitCase("bind", drawnForm(keepNyc + "/lending", drawn = keepNyc), listOf(nyc), listOf(nyc, lending)) {
                    it.bindGet shouldBe setOf("/lending")
                },
                ExplicitCase("remove", drawnForm(emptySet(), drawn = keepNyc), listOf(nyc), emptyList()) {
                    it.unbindGet shouldBe keepNyc
                },
                ExplicitCase("enable", drawnForm(keepNyc, drawn = keepNyc, markers = keepNyc), listOf(nyc), listOf(nycMarked)) {
                    it.markOn shouldBe keepNyc
                },
                ExplicitCase("clear", drawnForm(keepNyc, drawn = keepNyc, markersDrawn = keepNyc), listOf(nycMarked), listOf(nyc)) {
                    it.markOff shouldBe keepNyc
                },
                ExplicitCase("grant add", drawnForm(keepNyc, drawn = keepNyc, grants = setOf(POST_X)), listOf(nyc), listOf(nyc, grant)) {
                    it.grantAdd shouldBe setOf(POST_X)
                },
                ExplicitCase(
                    "grant remove",
                    drawnForm(keepNyc, drawn = keepNyc, grantsDrawn = setOf(POST_X)),
                    listOf(nyc, grant),
                    listOf(nyc),
                ) { it.grantRemove shouldBe setOf(POST_X) },
            )

        cases.forEach { case ->
            withClue("${case.name}: the change plans its one write") {
                val planned = planStale(case.real, case.form)
                case.write(planned)
                writeCount(planned) shouldBe 1
            }
            withClue("${case.name}: already stored, nothing is planned") {
                writeCount(planStale(case.already, case.form)) shouldBe 0
            }
        }
    }

    @Test
    fun `a drawn value outside its offered set is ignored, and a form with no drawn field reads as nothing drawn checked`() {
        // A drawn writes box that was not editable (not in namespaceWritesOffered) cannot clear a marker; with no drawn
        // fields at all an unticked bound node is not a removal.
        val notEditable =
            planStale(
                stored = listOf(getBinding("/nyc", marked = true)),
                form =
                    drawnForm(setOf("/nyc"), drawn = setOf("/nyc"), markersOffered = emptySet(), markersDrawn = setOf("/nyc")),
            )
        val noDrawnField =
            planStale(
                stored = listOf(getBinding("/nyc", marked = true)),
                form = drawnForm(emptySet(), drawn = emptySet()),
            )

        assertAll(
            { notEditable.markOff shouldBe emptySet() },
            { noDrawnField.unbindGet shouldBe emptySet() },
            { writeCount(noDrawnField) shouldBe 0 },
        )
    }

    private class ExplicitCase(
        val name: String,
        val form: ApiKeyForm.AssociationForm,
        val real: List<co.datapipelines.application.endpoints.EndpointKeyBinding>,
        val already: List<co.datapipelines.application.endpoints.EndpointKeyBinding>,
        val write: (co.datapipelines.application.endpoints.EndpointKeyService.AssociationChanges) -> Unit,
    )

    private fun writeCount(changes: co.datapipelines.application.endpoints.EndpointKeyService.AssociationChanges) =
        with(changes) { bindGet.size + markOn.size + markOff.size + unbindGet.size + grantAdd.size + grantRemove.size }

    /** A form drawn with `bindingsOffered` = the picker; every editable writes box offered, POST_X offered as a grant. */
    private fun drawnForm(
        selected: Set<String>,
        drawn: Set<String>,
        markers: Set<String> = emptySet(),
        markersDrawn: Set<String> = emptySet(),
        markersOffered: Set<String> = PLAN_PICKER.toSet(),
        grants: Set<Pair<co.datapipelines.application.endpoints.EndpointMethod, String>> = emptySet(),
        grantsDrawn: Set<Pair<co.datapipelines.application.endpoints.EndpointMethod, String>> = emptySet(),
    ) = ApiKeyForm.AssociationForm(
        selected = selected,
        offered = PLAN_PICKER.toSet(),
        markersOffered = markersOffered,
        markers = markers,
        grants = grants,
        grantsOffered = setOf(POST_X),
        drawn = drawn,
        markersDrawn = markersDrawn,
        grantsDrawn = grantsDrawn,
    )

    private fun planStale(
        stored: List<co.datapipelines.application.endpoints.EndpointKeyBinding>,
        form: ApiKeyForm.AssociationForm,
    ) = ApiKeyForm.planAssociations(form, PLAN_PICKER, stored)

    private fun grantBinding(grant: Pair<co.datapipelines.application.endpoints.EndpointMethod, String>) =
        getBinding(grant.second).copy(method = grant.first)

    private fun getBinding(
        path: String,
        marked: Boolean = false,
    ) = co.datapipelines.application.endpoints.EndpointKeyBinding(
        pathPrefix = path,
        apiKeyId = "dpk_1",
        workspaceId = workspace,
        createdBy = workspace,
        createdAt = now,
        allowNamespaceWrites = marked,
    )

    private val workspace = java.util.UUID.fromString("00000000-0000-0000-0000-000000001137")

    private companion object {
        val PLAN_PICKER = listOf("/", "/lending", "/nyc")
        val POST_X = co.datapipelines.application.endpoints.EndpointMethod.POST to "/lending/x"
    }

    private fun reasonFor(block: () -> Unit): Any? =
        shouldThrow<ApiKeyExpiryInvalidException> { block() }
            .details["reason"]
}
