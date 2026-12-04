package co.datapipelines.web.ui

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication

/**
 * 179 (D17) — the `/api-keys` page, pinned at the render. The workspace's `endpoint` keys,
 * admin-managed: what this test protects is the claims the page makes about the system:
 *
 *  - **The table names the creator.** The page lists the whole workspace's keys, so "created
 *    by" is a column, not an assumption.
 *  - **A key's authority is its ASSOCIATIONS.** The bound paths render in the wildcard form
 *    074 defined (`/nyc` covering everything beneath it); the ROOT reads as the whole-tree
 *    wildcard, never a double-slash.
 *  - **There is no `user` kind anywhere** — not a column, not a form choice (D16).
 *  - **The verbs are role-guarded** even though the route already refuses: the fragment must
 *    be safe rendered off its route (the sweep's rule, pinned here by name).
 *  - **Every timestamp is relative in the cell and absolute on hover.**
 */
class ApiKeysPageRenderTest {
    private val engine =
        SpringTemplateEngine().apply {
            setTemplateResolver(
                ClassLoaderTemplateResolver().apply {
                    prefix = "templates/"
                    suffix = ".html"
                    characterEncoding = "UTF-8"
                },
            )
        }

    private fun render(fill: WebContext.() -> Unit): String {
        val context =
            WebContext(
                JakartaServletWebApplication
                    .buildApplication(MockServletContext())
                    .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
            ).withRoles()
        context.setVariable("_csrf", mapOf("token" to "t", "parameterName" to "_csrf"))
        context.setVariable("workspaceHeaderFragment", "")
        context.setVariable("workspaceOptions", emptyList<Any>())
        context.setVariable("activeWorkspace", "acme")
        context.setVariable("activeTheme", "saas")
        context.setVariable("authenticated", true)
        context.setVariable("currentPath", "/api-keys")
        context.setVariable("keys", emptyList<Any>())
        context.setVariable(
            "kindChoices",
            ApiKeyForm.kindChoices(
                listOf(
                    co.datapipelines.auth.WorkspaceRole.AUTHOR,
                    co.datapipelines.auth.WorkspaceRole.PROMOTER,
                    co.datapipelines.auth.WorkspaceRole.WORKSPACE_ADMIN,
                ),
                mayCreateApiKeys = true,
                isSuperAdmin = true,
            ),
        )
        context.setVariable("expiryChoices", ApiKeyForm.EXPIRY_CHOICES)
        context.setVariable("expiryCustomWire", ApiKeyForm.CUSTOM)
        context.setVariable("bindingNodes", ApiKeyForm.bindingNodes(listOf("/nyc/mobility/briefing")))
        context.fill()
        return engine.process("api/keys", context)
    }

    private fun row(
        name: String = "ci",
        kind: String = "endpoint",
        createdBy: String = "Alice",
        boundPaths: List<String> = emptyList(),
        createdRelative: String = "3 days ago",
        createdAbsolute: String = "2026-09-05 09:00 UTC",
        lastUsedRelative: String = "never",
        lastUsedAbsolute: String? = null,
        expiresRelative: String = "never",
        expiresAbsolute: String? = null,
        isRevoked: Boolean = false,
        isExpired: Boolean = false,
        associationNodes: List<ApiKeyForm.AssociationNode> = emptyList(),
        namespaceWritePaths: List<String> = emptyList(),
    ) = ApiKeyRows.Row(
        id = "dpk_A7QxKF2MPLQR",
        name = name,
        kind = kind,
        prefix = "dpk_A7QxKF2MPLQR".take(ApiKeyRows.PREFIX_CHARS) + "…",
        createdBy = createdBy,
        actsAs = "ci (API key)",
        role = "api caller",
        boundPaths = boundPaths,
        createdRelative = createdRelative,
        createdAbsolute = createdAbsolute,
        lastUsedRelative = lastUsedRelative,
        lastUsedAbsolute = lastUsedAbsolute,
        expiresRelative = expiresRelative,
        expiresAbsolute = expiresAbsolute,
        isRevoked = isRevoked,
        isExpired = isExpired,
        associationNodes = associationNodes,
        namespaceWritePaths = namespaceWritePaths,
    )

    @Test
    fun `a key row renders its prefix, creator, associations and timestamps`() {
        val html =
            render {
                setVariable(
                    "keys",
                    listOf(
                        row(
                            boundPaths = listOf("/nyc/mobility"),
                            expiresRelative = "in 84 days",
                            expiresAbsolute = "2026-12-01 00:00 UTC",
                            lastUsedRelative = "2 hours ago",
                            lastUsedAbsolute = "2026-09-08 07:00 UTC",
                        ),
                    ),
                )
            }

        // D16's 12-character prefix — dpk_ plus eight — is the table's too.
        html shouldContain "dpk_A7QxKF2M…"
        html shouldContain ">Alice<"
        html shouldContain "/nyc/mobility/**"
        html shouldContain "title=\"2026-09-05 09:00 UTC\""
        html shouldContain ">3 days ago<"
        html shouldContain "title=\"2026-12-01 00:00 UTC\""
        html shouldContain ">in 84 days<"
        html shouldContain "title=\"2026-09-08 07:00 UTC\""
        html shouldContain ">2 hours ago<"
        // The verbs: association editor and delete, both present for a live key.
        html shouldContain "Edit associations"
        html shouldContain "data-verb=\"key-revoke\""
        html shouldContain "hx-post=\"/partials/api-keys/dpk_A7QxKF2MPLQR/bindings\""
    }

    /**
     * #1137 — the editor shows each GET node's direct namespace-writes marker as stored, and a parent whose last child
     * was unpublished (the picker no longer offers it) stays visible with its marker, so it can be cleared or removed.
     */
    @Test
    fun `the editor draws the stored marker, keeps a parent visible after its last child is unpublished, and explains once`() {
        // The workspace publishes nothing any more: the picker is the root alone, and /school/v1 is the key's own.
        val nodes =
            ApiKeyForm.associationNodes(
                ApiKeyForm.bindingNodes(emptyList()),
                listOf(binding("/school/v1", marked = true)),
                // The service's answer: the root may always be enabled; the emptied parent may not (but its marker clears).
                mapOf("/school/v1" to co.datapipelines.application.endpoints.EndpointKeyService.NamespaceWritesBlock.NO_PUBLISHED_ROUTE),
            )
        val html =
            render {
                setVariable(
                    "keys",
                    listOf(row(boundPaths = listOf("/school/v1"), associationNodes = nodes, namespaceWritePaths = listOf("/school/v1"))),
                )
            }
        val doc = org.jsoup.Jsoup.parse(html)

        doc.select("form.app-assoc-form input[name=bindingsOffered]").eachAttr("value") shouldBe listOf("/", "/school/v1")
        doc.select("form.app-assoc-form input[name=bindings][checked]").eachAttr("value") shouldBe listOf("/school/v1")
        doc.select("input[name=namespaceWrites][checked]").eachAttr("value") shouldBe listOf("/school/v1")
        doc.select("input[name=namespaceWritesOffered]").eachAttr("value") shouldBe listOf("/", "/school/v1")
        doc.select("input[name=namespaceWrites][disabled]").size shouldBe 0
        doc.select("form.app-assoc-form").text() shouldContain "No published route lies under this path"
        doc.select("form.app-assoc-form").text() shouldContain "(no published route)"
        doc.select("form.app-assoc-form").text() shouldContain "including routes published later"
        html.split("including routes published later").size shouldBe 2
        doc.select("[data-namespace-writes]").eachText() shouldBe listOf("writes /school/v1/**")
        // The boxes are keyboard controls with a visible name, described by the path they act on.
        val box = doc.selectFirst("input[name=namespaceWrites][value=/school/v1]")!!
        box.attr("type") shouldBe "checkbox"
        box.parent()!!.tagName() shouldBe "label"
        box.parent()!!.text() shouldBe "Allow namespace writes"
        box
            .attr("aria-describedby")
            .split(' ')
            .map { doc.getElementById(it)!!.text() }
            .first() shouldBe "/school/v1/**"
        box.attr("aria-describedby").split(' ').size shouldBe 2
    }

    /**
     * #1137 round 2 — every box the form draws CHECKED carries its drawn field with the same value, and no unchecked box
     * has one: the save tells a changed box from a replayed one by these fields alone. Counted per kind, with a floor of
     * one checked and one unchecked box each, so the case cannot pass on an empty form.
     */
    @Test
    fun `drawn fields match the boxes - every checked box of the three kinds has its drawn field, no unchecked box has one`() {
        val nodes =
            ApiKeyForm.associationNodes(
                ApiKeyForm.bindingNodes(listOf("/nyc/v1/revenue", "/lending/v1/summary")),
                listOf(binding("/nyc", marked = true), binding("/lending", marked = false), binding("/old", marked = true)),
                mapOf("/old" to co.datapipelines.application.endpoints.EndpointKeyService.NamespaceWritesBlock.NO_PUBLISHED_ROUTE),
            )
        val held = "POST /nyc/v1/revenue"
        val html =
            render {
                setVariable("methodRoutes", listOf(held, "DELETE /lending/v1/summary"))
                setVariable(
                    "keys",
                    listOf(row(boundPaths = listOf("/nyc", "/lending", "/old", held), associationNodes = nodes)),
                )
            }
        val form =
            org.jsoup.Jsoup
                .parse(html)
                .selectFirst("form.app-assoc-form")!!

        listOf("bindings" to "bindingsDrawn", "namespaceWrites" to "namespaceWritesDrawn", "grants" to "grantsDrawn")
            .forEach { (box, drawnField) ->
                val checked = form.select("input[type=checkbox][name=$box][checked]").eachAttr("value")
                val unchecked = form.select("input[type=checkbox][name=$box]:not([checked])").eachAttr("value")
                val drawn = form.select("input[type=hidden][name=$drawnField]").eachAttr("value")
                withClue("$box: checked $checked, unchecked $unchecked, $drawnField $drawn") {
                    (checked.size >= 1) shouldBe true
                    (unchecked.size >= 1) shouldBe true
                    drawn shouldBe checked
                    drawn.filter { it in unchecked } shouldBe emptyList()
                }
            }
    }

    @Test
    fun `a key whose editor the page did not build draws no namespace-writes box`() {
        val html = render { setVariable("keys", listOf(row(boundPaths = listOf("/nyc")))) }

        html shouldNotContain "name=\"namespaceWrites\""
        html shouldNotContain "name=\"namespaceWritesOffered\""
    }

    private fun binding(
        path: String,
        marked: Boolean,
    ) = co.datapipelines.application.endpoints.EndpointKeyBinding(
        pathPrefix = path,
        apiKeyId = "dpk_A7QxKF2MPLQR",
        workspaceId = java.util.UUID.randomUUID(),
        createdBy = java.util.UUID.randomUUID(),
        createdAt = java.time.Instant.parse("2026-09-05T09:00:00Z"),
        allowNamespaceWrites = marked,
    )

    @Test
    fun `the root association reads star-star, never double-slash-star-star`() {
        val html = render { setVariable("keys", listOf(row(boundPaths = listOf("/")))) }

        html shouldContain ">/**<"
        html shouldNotContain "//**"
    }

    @Test
    fun `a key with no associations says so - authorises nothing, not nothing at all`() {
        val html = render { setVariable("keys", listOf(row())) }

        html shouldContain "none — authorises nothing"
    }

    @Test
    fun `a deleted key keeps its row and loses its verbs`() {
        val html = render { setVariable("keys", listOf(row(isRevoked = true))) }

        html shouldContain ">deleted<"
        html shouldNotContain "hx-delete"
        html shouldNotContain "Edit associations"
    }

    /**
     * #215 (owner ruling 2026-09-24, `server_key.revoke`): a server key's Delete is a super
     * admin's. A workspace admin still sees the row — it is the workspace's key — but not a
     * verb the service would refuse (114: render only what the server accepts), while their
     * endpoint keys keep theirs.
     */
    @Test
    fun `a server key's Delete is drawn for a super admin only - an endpoint key's for the workspace admin too`() {
        fun deletes(superAdmin: Boolean): Map<String, Boolean> =
            listOf("endpoint", "server").associateWith { kind ->
                val html =
                    render {
                        withRoles(canAdminWorkspace = true, isSuperAdmin = superAdmin, roleLabel = "workspace admin")
                        setVariable("keys", listOf(row(kind = kind)))
                    }
                html.contains("data-verb=\"key-revoke\"")
            }

        deletes(superAdmin = false) shouldBe mapOf("endpoint" to true, "server" to false)
        deletes(superAdmin = true) shouldBe mapOf("endpoint" to true, "server" to true)
    }

    @Test
    fun `no user kind is offered or rendered - the MCP key is minted at login, never here`() {
        val html = render { setVariable("keys", listOf(row())) }

        // D16: the form offers endpoint (API key) and, to a super admin, server. `user` is
        // refused by the service for every role; a form that offered it would be teaching a
        // model the system no longer has.
        html shouldNotContain "value=\"user\""
        html shouldContain "value=\"endpoint\""
        html shouldContain "value=\"server\""
        html shouldNotContain "name=\"scope\""
    }

    @Test
    fun `the create form's fields are in the page's order - Kind, Name, Expiry, Associations`() {
        val html = render { }

        val order =
            listOf(
                "name=\"kind\"",
                "id=\"key-name\"",
                "id=\"key-expiry\"",
                "id=\"key-bindings-field\"",
            ).map { html.indexOf(it) }

        withClue("one of the four fields is missing: $order") { order.none { it < 0 } shouldBe true }
        withClue("the fields render out of order: $order") { order shouldBe order.sorted() }
    }

    @Test
    fun `the page carries no inline style attribute`() {
        val source =
            javaClass.classLoader
                .getResourceAsStream("templates/api/keys.html")!!
                .readBytes()
                .decodeToString()
        source shouldNotContain "style=\""
    }
}
