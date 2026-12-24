package co.datapipelines.web.ui

import co.datapipelines.web.ui.site.DocJsonLd
import co.datapipelines.web.ui.site.PublicPage
import co.datapipelines.web.ui.site.SITE_ORIGIN
import co.datapipelines.web.ui.site.SiteExplore
import co.datapipelines.web.ui.site.SitePages
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.ResponseBody
import org.springframework.web.servlet.ModelAndView
import java.util.concurrent.TimeUnit

/**
 * The in-product spec set (033): `GET /docs` (grouped index) and `GET /docs/{slug}`.
 *
 * **Public since 073.** Both routes are `permitAll`, GET-only and read-only. What they serve
 * is the prepared documentation view: packaged prose and the installed public settings.
 * Each request captures that view once. The index lists fixed titles and descriptions.
 *
 * Anonymous requests get the PUBLIC site chrome (`docs/index-public`, `docs/doc-public`):
 * the marketing header and footer, the SEO head, and no link into the authenticated app.
 * Signed-in requests keep the app chrome exactly as before — the docs are still a nav entry
 * inside the product, and a logged-in reader should not be thrown out to the marketing site.
 * The two views differ only in their layout; the body is the same rendered Markdown.
 *
 * The authentication answer comes from the `authenticated` model attribute that
 * [UiWorkspaceAdvice] fills for every shell page (`ShellPage`, #652) — Spring runs its
 * `@ModelAttribute` methods before this handler, and reading it here keeps ONE definition
 * of "is there a principal" rather than a second `SecurityContextHolder` lookup that
 * could disagree.
 *
 * **Raw Markdown since 173** (§C.2): `GET /docs/{slug}.md` — and `GET /docs/{slug}` with
 * `Accept: text/markdown` — serve the packaged Markdown itself, with the same relative-link
 * rewrite the HTML gets ([DocsCatalog.markdown]). One handler, two patterns: Spring's
 * `produces` negotiation picks it over the HTML handler only when the caller asks for
 * Markdown, so a browser on `/docs/auth` still gets the page. It is the surface an agent
 * reads (`/llms.txt` links every doc's `.md`), the `<link rel="alternate">` on the HTML page
 * names it, and it is public for the same reason the HTML is.
 */
@Controller
class DocsController
    @Autowired
    constructor(
        private val docs: DocsCatalogSource,
    ) : ShellPage {
        constructor(docs: DocsCatalog) : this(DocsCatalogSource { docs })

        @GetMapping("/docs")
        fun index(
            model: Model,
            response: HttpServletResponse,
        ): String {
            val catalog = captureDocumentation(response, docs::capture)
            model.addAttribute("groups", catalog.index())
            if (isAuthenticated(model)) return "docs/index"
            publicCache(response)
            publicHead(
                model,
                title = "Documentation — datapipelines.co",
                description = INDEX_DESCRIPTION,
                path = "/docs",
            )
            return "docs/index-public"
        }

        @GetMapping("/docs/{slug}")
        fun doc(
            @PathVariable slug: String,
            model: Model,
            response: HttpServletResponse,
        ): ModelAndView {
            response.addHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT)
            val catalog = captureDocumentation(response, docs::capture)
            val rendered = catalog.render(slug.lowercase()) ?: return ModelAndView("error/404", HttpStatus.NOT_FOUND)
            model.addAttribute("docTitle", rendered.entry.title)
            model.addAttribute("docGroup", rendered.entry.group)
            model.addAttribute(
                "docHtml",
                // 033/B1 — this reaches the page as a model attribute inserted with th:utext,
                // so a "${" inside it is DATA and Thymeleaf never evaluates it (13 of the
                // packaged docs legitimately contain ${VAR} placeholders in YAML/env examples).
                // Do NOT "fix" this into an inline expression ([[...]] / [(...)]): inlining
                // would parse the doc body as a template and evaluate those placeholders.
                rendered.html,
            )
            if (isAuthenticated(model)) return ModelAndView("docs/doc", model.asMap())
            if (rendered.entry.slug != DocsCatalog.CONFIGURATION_SLUG) publicCache(response)
            val path = "/docs/${rendered.entry.slug}"
            publicHead(
                model,
                title = docPageTitle(rendered.entry.title),
                description = rendered.entry.description,
                path = path,
            )
            // 173 §C.4: TechArticle + BreadcrumbList, written from Kotlin like the FAQ block.
            model.addAttribute("docJsonLd", DocJsonLd.render(rendered.entry.title, rendered.entry.description, SITE_ORIGIN + path))
            return ModelAndView("docs/doc-public", model.asMap())
        }

        @GetMapping("/docs/{slug}.md", "/docs/{slug}", produces = [MARKDOWN])
        @ResponseBody
        fun markdown(
            @PathVariable slug: String,
            response: HttpServletResponse,
        ): ResponseEntity<String> {
            response.addHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT)
            val catalog = captureDocumentation(response, docs::capture)
            val rendered =
                catalog.render(slug.lowercase())
                    ?: return ResponseEntity
                        .status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.parseMediaType(MARKDOWN))
                        .body("# Not found\n\nNo document matches this name. The index is /llms.txt.\n")
            if (rendered.entry.slug != DocsCatalog.CONFIGURATION_SLUG) publicCache(response)
            return ResponseEntity.ok().contentType(MediaType.parseMediaType(MARKDOWN)).body(rendered.markdown)
        }

        private fun publicCache(response: HttpServletResponse) {
            response.setHeader(
                HttpHeaders.CACHE_CONTROL,
                CacheControl.maxAge(PublicPage.PAGE_MAX_AGE_MINUTES, TimeUnit.MINUTES).cachePublic().headerValue,
            )
        }

        /**
         * The SEO head for an anonymous doc page. Deliberately NOT [PublicPage.render]: the registry rows are the
         * hand-written cluster pages, and a doc's title and description come from the packaged
         * Markdown itself — but the og:/canonical/cache contract is the same one, from the same
         * constants, so the two surfaces cannot drift apart.
         */
        private fun publicHead(
            model: Model,
            title: String,
            description: String,
            path: String,
        ) {
            model.addAttribute("pageTitle", title)
            model.addAttribute("pageDescription", description)
            model.addAttribute("canonicalUrl", SITE_ORIGIN + path)
            model.addAttribute("ogImage", SITE_ORIGIN + PublicPage.DEFAULT_OG_IMAGE)
            model.addAttribute("extraCss", "/css/docs.css")
            // 173: the Markdown twin of this page, for the layout's <link rel="alternate"> (docs pages only).
            model.addAttribute("alternateMarkdown", if (path == "/docs") null else "$path$MARKDOWN_SUFFIX")
            // The public footer builds its engine column from the registry, on every public page.
            model.addAttribute("engines", SitePages.ENGINES)
            // 145: the header marks the current primary item; every docs route is "Docs".
            model.addAttribute("currentSitePath", "/docs")
        }

        private fun isAuthenticated(model: Model): Boolean = model.getAttribute("authenticated") == true

        companion object {
            /** What a search result shows before it truncates the title mid-word. */
            const val TITLE_MAX = 70

            /** Markdown, charset-qualified like `/skill.md` — the specs are full of em dashes and arrows. */
            const val MARKDOWN = "text/markdown;charset=UTF-8"

            /** The raw route's suffix: `/docs/auth` renders HTML, `/docs/auth.md` is the source. */
            const val MARKDOWN_SUFFIX = ".md"

            /** The brand suffix every doc page's title carries, so a result set reads as one site. */
            const val TITLE_SUFFIX = " — datapipelines.co docs"

            /**
             * The doc page's `<title>`: its H1 plus the brand suffix — unless that overruns the
             * display limit, in which case the H1's LEAD SEGMENT is used instead.
             *
             * Truncating a title mid-word is a broken-looking search result, and the specs here
             * write their H1s as "Short name — the long explanation" (`key-providers.md` is 63
             * characters before the suffix is added). Cutting at that natural break gives the
             * searcher the document's actual name; a blind `take(70)` gives them half a clause.
             * The word-boundary cut below is the last resort for an H1 with no break at all.
             */
            internal fun docPageTitle(h1: String): String {
                val full = h1 + TITLE_SUFFIX
                if (full.length <= TITLE_MAX) return full
                val lead = h1.split(" — ", ": ").first().trim()
                if (lead.isNotEmpty() && (lead + TITLE_SUFFIX).length <= TITLE_MAX) return lead + TITLE_SUFFIX
                val budget = TITLE_MAX - TITLE_SUFFIX.length
                return lead.take(budget).substringBeforeLast(' ').trimEnd() + TITLE_SUFFIX
            }

            /** One string, shared with `/explore` and `/llms.txt` through [SiteExplore.DOCS_INDEX_DESCRIPTION]. */
            private const val INDEX_DESCRIPTION = SiteExplore.DOCS_INDEX_DESCRIPTION
        }
    }
