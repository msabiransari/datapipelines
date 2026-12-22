package co.datapipelines.web.ui

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication
import java.net.URLClassLoader
import java.nio.file.Files

/**
 * The in-product docs screens (033), rendered exactly as DocsController hands them to the
 * engine — against the REAL packaged spec set (classpath:docs from processResources).
 *
 * 033/B2: the "no unresolved expression" assertion is scoped to the CHROME (layout, nav,
 * docs-index markup). The doc body is exempt BY DESIGN: it reaches the page via th:utext,
 * so a `${...}` inside it is data — and the positive proof that holds is the verbatim
 * survival of a real `${...}` sample from a real doc.
 */
class DocsRenderTest {
    private val catalog = DocsCatalog(javaClass.classLoader)

    @Test
    fun `heatmap is a row of the product chart type table`() {
        val html = requireNotNull(catalog.render("enums")).html
        Regex("""<tr>\s*<td><code>heatmap</code></td>""").containsMatchIn(html) shouldBe true
    }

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

    /**
     * 096 §G (review finding F4): the packaging is an ALLOWLIST, not a denylist.
     *
     * `processResources` used to take `include("*.md")` minus five excludes, so a new
     * Markdown file under `docs` was published — to the world, at `/docs/<slug>`, on the public site's
     * sitemap — the moment it landed, and the only thing between a contributor note and
     * that was somebody remembering to add an exclude. The Gradle block now names its 26
     * files; this pins the COUNT, so both directions are visible: a doc added to the build
     * file without a decision here, and a doc silently dropped from packaging (which is how
     * an in-product link goes dead).
     *
     * The count is asserted against the catalog built from the real classpath, so it fails
     * on what actually shipped rather than on what the build file says.
     */
    @Test
    fun `exactly the 26 allowlisted docs are packaged`() {
        val packaged = catalog.index().flatMap { it.docs }.map { it.slug }

        packaged.size shouldBe PACKAGED_DOCS
        packaged.distinct().size shouldBe PACKAGED_DOCS
        // The named exclusions stay out: contributor material and a not-yet-normative design.
        listOf(
            "spec-review-2026-08",
            "arch-audit-2026-08",
            "test-gap-2026-09",
            "semantic-layer-research",
            "template-hierarchy-design",
        ).forEach { packaged shouldNotContain it }
    }

    /**
     * #699 — the scheduler's contract is packaged AND grouped under the Operations manual: the
     * marketing page `/pipeline-scheduling` links `/docs/scheduler`, so a dropped include is a
     * dead link on the public site, and a doc moved to another group is a reader who cannot find it.
     */
    @Test
    fun `the scheduler doc is packaged under the Operations manual and renders`() {
        val operations = catalog.index().single { it.name == "Operations manual" }
        operations.docs.map { it.slug } shouldContain "scheduler"
        val doc = catalog.render("scheduler") ?: error("scheduler.md must be packaged (#699)")
        doc.html shouldContain "TODAY"
    }

    /**
     * #1120 — the relay contract is packaged AND read beside the dashboard document under Contracts: the agent manual,
     * the handshake and the error reference send a host's builder to `/docs/dashboard-relay`, so a dropped include is a
     * dead link in every one of them. It renders its fourteen numbered sections, its two `html` code samples stay text
     * (the page lines are escaped, never markup), and the source carries no tracker number for a reader to chase.
     */
    @Test
    fun `the relay doc is packaged beside the dashboards doc and renders its sections as text`() {
        val contracts =
            catalog
                .index()
                .single { it.name == "Contracts" }
                .docs
                .map { it.slug }
        contracts.indexOf("dashboard-relay") shouldBe contracts.indexOf("dashboards") + 1
        val doc = catalog.render("dashboard-relay") ?: error("dashboard-relay.md must be packaged (#1120)")

        (1..RELAY_SECTIONS).forEach { n -> doc.html shouldContain Regex("<h2[^>]*>$n\\. ") }
        doc.html shouldNotContain "<script"
        doc.html shouldNotContain "<link "
        doc.html shouldContain "&lt;script src="
        val source =
            checkNotNull(javaClass.classLoader.getResource("docs/dashboard-relay.md")) {
                "dashboard-relay.md is not on the classpath"
            }.readText()
        Regex("""(?<![\w/-])#\d{2,}\b""").findAll(source).map { it.value }.toList() shouldBe emptyList()
    }

    /** #1358: the reference's generated sections. Its placeholders and markers must never reach the page as markup or stray text. */
    @Test
    fun `the generated configuration reference shows its placeholders as text and hides its markers`() {
        val html = catalog.render("configuration")?.html ?: error("configuration.md must be packaged")
        html shouldNotContain "(settings "
        html shouldContain "<code>&lt;runtime-login-password&gt;</code>"
        html shouldNotContain "<runtime-login-password>"
        html shouldContain "<td><code>datapipelines.redis.port</code></td>"
        html shouldContain "<li><code>datapipelines.redis.port</code>: for example "
    }

    @Test
    fun `the docs index renders all groups and titles with clean chrome`() {
        val html =
            engine.process(
                "docs/index",
                webContext().apply { setVariable("groups", catalog.index()) },
            )

        html shouldContain "Operations manual"
        html shouldContain "Contracts"
        html shouldContain "Reference"
        html shouldContain "href=\"/docs/deployment\""
        html shouldContain "href=\"/docs/mcp-server\""
        html shouldContain "href=\"/docs/pipeline-contract\""

        // " th:" with the leading space — an unprocessed th:* attribute. Comments are
        // stripped first: the layout documents its own contract in prose ("th:if CANNOT
        // share an element with th:replace"), and the root's xmlns:th declaration survives
        // every render legitimately.
        val swept = html.replace(COMMENTS, "")
        swept shouldNotContain " th:"
        swept shouldNotContain ("\${")
    }

    @Test
    fun `a rendered doc page keeps dollar-brace placeholders verbatim and its chrome clean`() {
        val doc = catalog.render("auth") ?: error("auth doc must be packaged")
        val sample =
            Regex("""\$\{[^}]+}""").find(doc.html)?.value
                ?: error("auth.md carries a \${...} sample (033/B) — the test would be vacuous without it")

        val html =
            engine.process(
                "docs/doc",
                webContext().apply { setVariable("docHtml", doc.html) },
            )

        // B2 positive: the placeholder is DATA — th:utext inserted it literally.
        html shouldContain sample
        // GFM tables and heading anchors actually render.
        html shouldContain "<table>"
        html shouldContain "id=\""
        // B2 scope: the CHROME (everything up to the doc body) is expression-free —
        // comments stripped (they quote th:* in prose) and " th:" with a leading space
        // (the layout root's xmlns:th declaration is legitimate).
        val chrome = html.substringBefore("<article").replace(COMMENTS, "")
        chrome shouldNotContain " th:"
        chrome shouldNotContain ("\${")
    }

    @Test
    fun `every packaged doc renders through the docs-doc template without error`() {
        catalog.index().flatMap { it.docs }.shouldNotBeEmpty()
        catalog.index().flatMap { it.docs }.forEach { entry ->
            val rendered = catalog.render(entry.slug) ?: error("${entry.slug} indexed but not rendered")
            engine.process(
                "docs/doc",
                webContext().apply { setVariable("docHtml", rendered.html) },
            ) shouldContain "<article"
        }
    }

    /**
     * #190 (188): raw HTML in a doc source is TEXT on the page. The rendered body reaches
     * `th:utext` in `docs/doc.html` and `doc-public.html`, so the renderer is the only
     * escape between a Markdown file and the browser. The fixture set is the real slug
     * list (the catalog refuses a doc outside its grouping), one of which carries the
     * two payloads a stored-XSS review reaches for; the loader has NO parent so the
     * packaged docs cannot satisfy the assertion by accident. Falsified at birth: with
     * `escapeHtml(true)` removed from the builder the `<script>` survives verbatim.
     */
    @Test
    fun `raw html in a doc source renders as text - a script or an onerror image never reaches the page`() {
        val fixtures = Files.createTempDirectory("dp-docs-fixture")
        val docs = fixtures.resolve("docs")
        Files.createDirectories(docs)
        val slugs = catalog.index().flatMap { group -> group.docs.map { it.slug } }
        slugs.forEach { slug -> docs.resolve("$slug.md").toFile().writeText("# $slug\n\nA fixture.\n") }
        val payload =
            """
            # readme

            Before <script>alert('docs')</script> after.

            <img src=x onerror="alert('docs')">

            <div class="x">block</div>

            A `<code>` span stays what it was.
            """.trimIndent()
        docs.resolve("readme.md").toFile().writeText(payload)
        val loader = URLClassLoader(arrayOf(fixtures.toUri().toURL()), null)

        val html = DocsCatalog(loader).render("readme")!!.html

        html shouldNotContain "<script>"
        html shouldNotContain "<img"
        html shouldNotContain "<div class="
        // No tag on the page carries the handler: every `<` that reaches the browser as a
        // tag is the renderer's own (h1/p/code), and none of those has an attribute.
        Regex("<[a-zA-Z][^>]*onerror").containsMatchIn(html) shouldBe false
        html shouldContain "&lt;script&gt;alert('docs')&lt;/script&gt;"
        html shouldContain "&lt;img src=x onerror=&quot;alert('docs')&quot;&gt;"
        html shouldContain "&lt;div class=&quot;x&quot;&gt;block&lt;/div&gt;"
        html shouldContain "<code>&lt;code&gt;</code>"
        fixtures.toFile().deleteRecursively()
    }

    @Test
    fun `an unknown slug is a 404, never the 500 handler`() {
        val mv =
            DocsController(catalog).doc(
                "no-such-doc",
                org.springframework.ui.ExtendedModelMap(),
                MockHttpServletResponse(),
            )

        mv.status shouldBe HttpStatus.NOT_FOUND
        mv.viewName shouldBe "error/404"
    }

    private fun webContext(): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        ).withRoles().apply { fillLayoutChrome() }

    private companion object {
        /** The 26 filenames modules/web/build.gradle.kts names, one per deliberate publish (the 26th: #1120). */
        const val PACKAGED_DOCS = 26

        /** The relay document's numbered sections, the design record's fourteen in order. */
        const val RELAY_SECTIONS = 14

        val COMMENTS = Regex("<!--[\\s\\S]*?-->")
    }

    /** The UiWorkspaceAdvice set every layout render needs. */
    private fun WebContext.fillLayoutChrome() {
        setVariable("_csrf", mapOf("token" to "t"))
        setVariable("workspaceHeaderFragment", "")
        setVariable("workspaceOptions", emptyList<Any>())
        setVariable("activeWorkspace", null)
        setVariable("activeTheme", "saas")
        setVariable("authenticated", true)
        setVariable("currentPath", "/docs")
    }
}
