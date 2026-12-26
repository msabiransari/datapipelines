package co.datapipelines.web.pipelines

import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.DesignKind
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.release.StoredReleaseRow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * [PromotableView] — the listing rule R2a (promotion-tree-walk, #523 §E), the same for the five families: X is a row
 * when N(X) > T(X) and X's SOURCE pointer names a release. N, the name and the identity come from the source
 * projection; T is the target's highest stored RELEASED number for the same `id` (0 when it has no row). No pointer
 * number and no hash is compared with anything.
 */
class PromotableViewTest {
    @Test
    fun `a viewer never contacts the peer and a promoter recovers each private inventory arm independently`() {
        val scope = UUID.randomUUID()

        fun session(role: WorkspaceRole) =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "reader@e.test",
                "Reader",
                AuthMethod.OIDC,
                workspace = WorkspaceContext(scope, "acme", role),
            )
        val peer = mockk<PromotionTargetClient>()
        every { peer.targetBaseUrl } returns "https://target.example.test"
        val records = mockk<PromotionStoredReleases>()
        PromotionFamilies.ALL.forEach { key -> every { records.rowsOf(scope, key) } returns emptyList() }
        val designs = mockk<DesignBrowser>()
        val views = PromotableViews(records, peer, mockk(), mockk(), privateDesigns = designs)
        val viewer = views.viewFor(session(WorkspaceRole.VIEWER))
        viewer.pages shouldBe ReadLens.Everything
        viewer.shapes shouldBe ReadLens.Everything
        verify(exactly = 0) { peer.cachedInventory(any()) }
        val promoter = session(WorkspaceRole.PROMOTER)
        val names = ReadLens.Only(setOf("Guide"))
        every { designs.admitted(scope, DesignKind.PAGE, emptyMap()) } returns names
        every { designs.admitted(scope, DesignKind.SHAPE, emptyMap()) } returns names
        val both = mapOf("page" to PromotionWire.FamilyInventory(), "shape" to PromotionWire.FamilyInventory())

        fun answer(arms: Map<String, PromotionWire.FamilyInventory>): LensedView {
            val inventory = emptyInventory().copy(families = emptyFamilies() + arms)
            every { peer.cachedInventory("acme") } returns PromotionTargetClient.CachedInventory.Present(inventory)
            return views.viewFor(promoter)
        }
        every { peer.cachedInventory("acme") } returns PromotionTargetClient.CachedInventory.Unreachable("connect_refused", "x")
        val outage = views.viewFor(promoter)
        outage.unavailableFamilies shouldBe both.keys
        outage.pages shouldBe ReadLens.NOTHING
        outage.shapes shouldBe ReadLens.NOTHING
        val unsupported = PromotionWire.FamilyInventory(formatVersions = listOf(99))
        for (wire in both.keys) {
            for (peerArms in listOf(both - wire, both + (wire to unsupported))) {
                val partial = answer(peerArms)
                partial.unavailableFamilies shouldBe setOf(wire)
                partial.pages shouldBe if (wire == "page") ReadLens.NOTHING else names
                partial.shapes shouldBe if (wire == "shape") ReadLens.NOTHING else names
                val live = answer(both)
                live.unavailableFamilies shouldBe emptySet<String>()
                live.pages shouldBe names
                live.shapes shouldBe names
            }
        }
    }

    @Test
    fun `per family - N above T is listed, N equal to T is not, equal content at a higher number is listed`() {
        FAMILIES.forEach { family ->
            withClue(family.wire) {
                val source =
                    listOf(
                        row("$family/newer", "id-newer", 3, "h-new"),
                        row("$family/equal", "id-equal", 2, "h-equal"),
                        row("$family/same_content", "id-same", 4, "h-shared"),
                        row("$family/absent_there", "id-absent", 1, "h-absent"),
                    )
                val target =
                    listOf(
                        stored("id-newer", "$family/newer", 2, "h-old"),
                        stored("id-equal", "$family/equal", 2, "h-equal"),
                        stored("id-same", "$family/same_content", 3, "h-shared"),
                    )

                val rows = PromotableView.rowsOf(family, source, inventory(family, target))

                rows.map { it.name } shouldContainExactly listOf("$family/absent_there", "$family/newer", "$family/same_content")
                rows.map { it.targetVersion } shouldContainExactly listOf(0, 2, 3)
                rows.map { it.localVersion } shouldContainExactly listOf(1, 3, 4)
            }
        }
    }

    @Test
    fun `per family - a source pointer on a draft and an object with no pointer are never rows`() {
        FAMILIES.forEach { family ->
            withClue(family.wire) {
                val source =
                    listOf(
                        row("$family/draft_pointer", "id-draft", 3, "h", pointer = StoredReleaseRow.POINTER_OTHER),
                        row("$family/no_pointer", "id-none", 2, "h", pointer = StoredReleaseRow.POINTER_NONE, current = null),
                    )

                PromotableView.rowsOf(family, source, inventory(family, emptyList())) shouldBe emptyList()
            }
        }
    }

    @Test
    fun `per family - the target row is matched by id when the names differ, and another id's row hides nothing`() {
        FAMILIES.forEach { family ->
            withClue(family.wire) {
                val source =
                    listOf(
                        row("$family/renamed_here", "id-renamed", 2, "h2"),
                        row("$family/shared_name", "id-mine", 1, "h1"),
                    )
                val target =
                    listOf(
                        // A26: the same id under its old name — T is 2, so the row is not newer.
                        stored("id-renamed", "$family/old_name", 2, "h2"),
                        // Another object of the same name at 9: it does not hide this one.
                        stored("id-theirs", "$family/shared_name", 9, "h9"),
                    )

                val rows = PromotableView.rowsOf(family, source, inventory(family, target))

                rows.map { it.name } shouldContainExactly listOf("$family/shared_name")
                rows.single().targetVersion shouldBe 0
                rows.single().id shouldBe "id-mine"
            }
        }
    }

    @Test
    fun `the three-state case - N 5 against T 0, T 2 and T 5 with no pointer there - listed, listed, not listed`() {
        val source = listOf(row("acme/p", "id-p", 5, "h5"))
        val against = { target: List<PromotionWire.StoredRelease> ->
            PromotableView.rowsOf(FamilyKey.PIPELINE, source, inventory(FamilyKey.PIPELINE, target)).map { it.name }
        }

        against(emptyList()) shouldContainExactly listOf("acme/p")
        against(listOf(stored("id-p", "acme/p", 2, "h2", pointer = PromotionWire.POINTER_NONE, current = null))) shouldContainExactly
            listOf("acme/p")
        against(listOf(stored("id-p", "acme/p", 5, "h5", pointer = PromotionWire.POINTER_NONE, current = null))) shouldBe emptyList()
    }

    @Test
    fun `the control - the same T 2 and T 5 with the pointer on a release give the same answers, whatever is served`() {
        val source = listOf(row("acme/p", "id-p", 5, "h5"))
        val against = { target: List<PromotionWire.StoredRelease> ->
            PromotableView.rowsOf(FamilyKey.PIPELINE, source, inventory(FamilyKey.PIPELINE, target)).map { it.name }
        }

        against(listOf(stored("id-p", "acme/p", 2, "h2", current = 1))) shouldContainExactly listOf("acme/p")
        against(listOf(stored("id-p", "acme/p", 5, "h5", current = 2))) shouldBe emptyList()
    }

    @Test
    fun `the view's lenses and rows are its five families' rows, and the template id is its name`() {
        val projection =
            PromotionStoredReleases.Projection(
                templates = listOf(row("acme/sql/t", "acme/sql/t", 2, "ht")),
                parameterSets = listOf(row("acme/sets/s", "id-s", 1, "hs")),
                pipelines = listOf(row("acme/p", "id-p", 3, "hp"), row("acme/draft", "id-d", 1, "hd", StoredReleaseRow.POINTER_OTHER)),
                visualizations = listOf(row("acme/viz/v", "id-v", 1, "hv")),
                dashboards = listOf(row("acme/dash/d", "id-dd", 1, "hdd")),
            )
        val view = PromotableView.of(projection, emptyInventory())

        view.pipelineLens.admits("acme/p") shouldBe true
        view.pipelineLens.admits("acme/draft") shouldBe false
        view.templateLens.admits("acme/sql/t") shouldBe true
        view.parameterSetLens.admits("acme/sets/s") shouldBe true
        view.visualizationsLens.admits("acme/viz/v") shouldBe true
        view.dashboardsLens.admits("acme/dash/d") shouldBe true
        view.examinedPipelines shouldBe 2
        view.rows(FamilyKey.TEMPLATE).single().id shouldBe "acme/sql/t"
        view.rows(FamilyKey.DASHBOARD).single().id shouldBe "id-dd"
    }

    /** An empty workspace is a legal input (r8 D45, base line 14): no row and no lens name on any family, nothing examined. */
    @Test
    fun `an empty workspace is a legal input - no row on any family and nothing examined`() {
        val projection = PromotionStoredReleases.Projection(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

        val view = PromotableView.of(projection, emptyInventory())

        PromotionFamilies.RANKED.forEach { family -> view.rows(family) shouldBe emptyList() }
        view.pipelineLens.admits("acme/p") shouldBe false
        view.examinedPipelines shouldBe 0
    }

    // ---- level 2: the API arm, by the same rule --------------------------------------------------------

    @Test
    fun `an API - N above T is listed, N equal to T is not, T is the newest STORED number and never the served one`() {
        val source = listOf(api("/acme/v1/newer", "GET", 3), api("/acme/v1/equal", "GET", 2))
        val target =
            listOf(
                storedApi("/acme/v1/newer", "GET", 2),
                // stores 2 and serves 1: T is 2, so N 2 is not newer
                storedApi("/acme/v1/equal", "GET", 2, current = 1),
            )

        val rows = PromotableView.rowsOf(FamilyKey.API_ENDPOINT, source.map { it.asReleaseRow() }, apiInventory(target))

        rows.map { it.name } shouldContainExactly listOf("/acme/v1/newer")
        rows.single().targetVersion shouldBe 2
        rows.single().localVersion shouldBe 3
    }

    @Test
    fun `an API - the same path under another method is another row, the T of one hides nothing of the other`() {
        val source = listOf(api("/acme/v1/orders", "GET", 2), api("/acme/v1/orders", "POST", 2))
        val target = listOf(storedApi("/acme/v1/orders", "GET", 2))

        val rows = PromotableView.rowsOf(FamilyKey.API_ENDPOINT, source.map { it.asReleaseRow() }, apiInventory(target))

        rows.map { it.name } shouldContainExactly listOf("POST /acme/v1/orders")
        rows.single().targetVersion shouldBe 0
        rows.single().route?.method shouldBe "POST"
    }

    @Test
    fun `an API against an inventory without api_endpoint family is no row although N is above 0`() {
        val source = listOf(api("/acme/v1/orders", "GET", 4))

        PromotableView.rowsOf(FamilyKey.API_ENDPOINT, source.map { it.asReleaseRow() }, emptyInventory(includeApi = false)) shouldBe
            emptyList()
        PromotableView
            .rowsOf(
                FamilyKey.API_ENDPOINT,
                source.map {
                    it.asReleaseRow()
                },
                apiInventory(emptyList()),
            ).map { it.name } shouldContainExactly
            listOf("/acme/v1/orders")
    }

    /**
     * The ONE case that the arm calls the shared rule: every pointer state of the source row a pipeline uses, against #523's
     * T variation — nothing stored, T 2 and T 5, each with no pointer there and with the pointer on a release — gives the
     * same (target, local) answers for an API as for a pipeline, listed and not listed alike; a legacy route is never a row.
     */
    @Test
    fun `an API follows the shared rule - the pointer states a pipeline uses give the same answers, and a legacy route is never a row`() {
        val states =
            listOf(
                StoredReleaseRow.POINTER_RELEASE to 5,
                StoredReleaseRow.POINTER_OTHER to 5,
                StoredReleaseRow.POINTER_NONE to null,
            )
        val targets: List<Triple<Int, String, Int?>?> =
            listOf(
                null,
                Triple(2, PromotionWire.POINTER_NONE, null),
                Triple(2, PromotionWire.POINTER_RELEASED, 1),
                Triple(5, PromotionWire.POINTER_NONE, null),
                Triple(5, PromotionWire.POINTER_RELEASED, 2),
            )
        val answers = ArrayList<Int>()
        states.forEach { (pointer, current) ->
            targets.forEach { target ->
                withClue("$pointer against $target") {
                    val asPipeline =
                        PromotableView.rowsOf(
                            FamilyKey.PIPELINE,
                            listOf(row("acme/p", "id-p", 5, "h", pointer = pointer, current = current)),
                            inventory(
                                FamilyKey.PIPELINE,
                                listOfNotNull(target?.let { (t, there, served) -> stored("id-p", "acme/p", t, "h$t", there, served) }),
                            ),
                        )
                    val apiTarget = listOfNotNull(target?.let { (t, there, served) -> storedApi("/acme/v1/p", "GET", t, there, served) })
                    val asApi =
                        PromotableView.rowsOf(
                            FamilyKey.API_ENDPOINT,
                            listOf(api("/acme/v1/p", "GET", 5, pointer = pointer, current = current))
                                .filterNot { it.legacy }
                                .map { it.asReleaseRow() },
                            apiInventory(apiTarget),
                        )
                    asApi.map { it.targetVersion to it.localVersion } shouldBe asPipeline.map { it.targetVersion to it.localVersion }
                    answers += asApi.size
                }
            }
        }
        withClue("the grid holds both answers, listed and not listed: $answers") {
            answers.toSet() shouldBe setOf(0, 1)
        }
        PromotableView
            .of(
                PromotionStoredReleases.Projection(
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    endpoints = listOf(api("/acme/v1/old", "GET", 3, legacy = true)),
                ),
                apiInventory(emptyList()),
            ).endpoints shouldBe emptyList()
    }

    @Test
    fun `the API lens holds the route keys of the rows - a GET is its bare path, another method is METHOD path`() {
        val projection =
            PromotionStoredReleases.Projection(
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                endpoints = listOf(api("/acme/v1/orders", "GET", 1), api("/acme/v1/orders", "PUT", 1)),
            )

        val view = PromotableView.of(projection, apiInventory(emptyList()))

        view.endpointLens.admits("/acme/v1/orders") shouldBe true
        view.endpointLens.admits("PUT /acme/v1/orders") shouldBe true
        view.endpointLens.admits("POST /acme/v1/orders") shouldBe false
        view.endpointLens.admits("GET /acme/v1/orders") shouldBe false
    }

    @Test
    fun `the unavailable view and the view of a dashboard key admit no route key`() {
        val client = mockk<PromotionTargetClient>()
        every { client.cachedInventory("acme") } returns PromotionTargetClient.CachedInventory.Unreachable("connect_refused", "x")
        every { client.targetBaseUrl } returns "https://uat.example.test"
        val views = PromotableViews(mockk(), client, mockk(relaxed = true), mockk<DashboardKeyBindingRepository>(relaxed = true))
        val workspace = UUID.randomUUID()

        val unavailable =
            views.viewFor(
                AuthenticatedPrincipal(
                    UUID.randomUUID(),
                    "p@e.test",
                    "P",
                    AuthMethod.OIDC,
                    workspace = WorkspaceContext(workspace, "acme", WorkspaceRole.PROMOTER),
                ),
            )
        val dashboardKey =
            views.viewFor(
                AuthenticatedPrincipal(
                    userId = UUID.randomUUID(),
                    email = "app@e.test",
                    displayName = "host app",
                    authMethod = AuthMethod.API_KEY,
                    keyId = "dpk_ABCDEFGHIJKL",
                    workspaceName = "acme",
                    workspace = WorkspaceContext(workspace, "acme", WorkspaceRole.VIEWER),
                    keyKind = ApiKeyKind.DASHBOARD,
                    keyRole = KeyRole.DASHBOARD_VIEWER,
                ),
            )

        listOf("/acme/v1/orders", "POST /acme/v1/orders").forEach { key ->
            withClue(key) {
                unavailable.endpoints.admits(key) shouldBe false
                dashboardKey.endpoints.admits(key) shouldBe false
            }
        }
        unavailable.isLensed shouldBe true
        dashboardKey.isLensed shouldBe true
    }

    private fun api(
        path: String,
        method: String,
        newest: Int,
        pointer: String = StoredReleaseRow.POINTER_RELEASE,
        current: Int? = newest,
        legacy: Boolean = false,
    ) = StoredEndpointReleaseRow(path, method, legacy, newest, "h-$method-$path-$newest", pointer, current)

    private fun storedApi(
        path: String,
        method: String,
        newest: Int,
        pointer: String = PromotionWire.POINTER_RELEASED,
        current: Int? = newest,
    ) = PromotionWire.StoredRelease(
        identity = listOf(path, method),
        name = path,
        version = newest,
        bodyHash = "h-$method-$path-$newest",
        formatVersion = 1,
        visibility = PromotionWire.VISIBILITY_ELIGIBLE,
        currentVersion = current,
        pointerState = pointer,
    )

    private fun apiInventory(rows: List<PromotionWire.StoredRelease>) =
        PromotionWire.Inventory(
            envelopeVersion = PromotionWire.ENVELOPE_VERSION,
            deployment = "uat",
            authoringEnabled = false,
            workspace = "acme",
            families = emptyFamilies(includeApi = true) + ("api_endpoint" to PromotionWire.FamilyInventory(storedReleases = rows)),
        )

    private fun row(
        name: String,
        id: String,
        newest: Int,
        hash: String,
        pointer: String = StoredReleaseRow.POINTER_RELEASE,
        current: Int? = newest,
    ) = StoredReleaseRow(id, name, name.substringAfterLast('/'), newest, hash, pointer, current)

    private fun stored(
        id: String,
        name: String,
        newest: Int,
        hash: String,
        pointer: String = PromotionWire.POINTER_RELEASED,
        current: Int? = newest,
    ) = PromotionWire.StoredRelease(
        identity = listOf(id),
        name = name,
        version = newest,
        bodyHash = hash,
        formatVersion = 1,
        visibility = PromotionWire.VISIBILITY_ELIGIBLE,
        currentVersion = current,
        pointerState = pointer,
    )

    private fun emptyInventory(includeApi: Boolean = true) =
        PromotionWire.Inventory(
            envelopeVersion = PromotionWire.ENVELOPE_VERSION,
            deployment = "uat",
            authoringEnabled = false,
            workspace = "acme",
            families = emptyFamilies(includeApi),
        )

    private fun emptyFamilies(includeApi: Boolean = true): Map<String, PromotionWire.FamilyInventory> =
        linkedMapOf<String, PromotionWire.FamilyInventory>(
            "template" to PromotionWire.FamilyInventory(),
            "parameter_set" to PromotionWire.FamilyInventory(),
            "pipeline" to PromotionWire.FamilyInventory(),
            "visualization" to PromotionWire.FamilyInventory(),
            "dashboard" to PromotionWire.FamilyInventory(),
        ).apply {
            if (includeApi) put("api_endpoint", PromotionWire.FamilyInventory())
        }

    private fun inventory(
        family: FamilyKey,
        rows: List<PromotionWire.StoredRelease>,
    ) = PromotionWire.Inventory(
        envelopeVersion = PromotionWire.ENVELOPE_VERSION,
        deployment = "uat",
        authoringEnabled = false,
        workspace = "acme",
        families = emptyFamilies(includeApi = true) + (family.wire to PromotionWire.FamilyInventory(storedReleases = rows)),
    )

    private companion object {
        val FAMILIES = PromotionFamilies.RANKED
    }
}
