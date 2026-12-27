package co.datapipelines.web.ui

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.CustomBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.renderer.NodeRenderer
import org.commonmark.renderer.html.AttributeProvider
import org.commonmark.renderer.html.HtmlNodeRendererContext
import org.commonmark.renderer.html.HtmlRenderer
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import java.nio.file.Paths

/**
 * An immutable documentation view. The packaged prose is rendered once; configuration publication prepares
 * a replacement for the one document with installed setting definitions.
 *
 * Packaging (which files land on the classpath, and the excluded set) lives in
 * `modules/web/build.gradle.kts` (`processResources`); the grouping below is the owner-approved
 * Operations manual / Contracts / Reference split. A doc that reaches the classpath without a
 * group fails fast here — grouping is a deliberate decision, not a default.
 *
 * Link rewriting (033 §A — the docs-link rule and the exclusion policy only work together):
 * every relative link resolves to a packaged slug (`/docs/{slug}`) or is rewritten to the
 * canonical GitHub URL for that path. Nothing ships as a dead relative href — the excluded
 * docs (`SPEC-REVIEW-2026-08.md`, the docs/superpowers tree, …) and everything outside `docs`
 * (`../DEVELOPMENT.md`, `../LICENSE`, …) are public in the AGPL repo, so the GitHub rewrite
 * is always reachable. Fragments pass through untouched on both branches: doc sources carry
 * GitHub-style anchors already, and the rendered heading ids use the SAME slug algorithm
 * `scripts/docs-audit.sh` implements ([githubSlug], duplicate-suffixed per document).
 * `DocsRenderingTest` asserts BOTH branches stay non-vacuous.
 */
class DocsCatalog private constructor(
    private val sources: Sources,
    prepared: Map<String, RenderedDoc>?,
) : DocsCatalogSource {
    constructor(classLoader: ClassLoader) : this(loadSources(classLoader), null)

    /** A prepared catalog can supply its own fixed view to database-free callers. */
    override fun capture(): DocsCatalog = this

    private data class Sources(
        val markdown: Map<String, String>,
        val paths: Set<String>,
    )

    /**
     * One index row: slug, display title (first H1), group name, and the meta description
     * the public doc page publishes (073 §C).
     */
    data class DocEntry(
        val slug: String,
        val title: String,
        val group: String,
        val description: String,
    )

    /** A named section of the docs index, in display order. */
    data class DocGroup(
        val name: String,
        val docs: List<DocEntry>,
    )

    /**
     * A rendered doc: its index entry, the memoized HTML body, the anchor ids it emits, and
     * (173 §C.2) the raw Markdown with the same §A link rewrite applied — every relative
     * link resolves to `/docs/{slug}.md` or to GitHub, so the text served at
     * `/docs/{slug}.md` and concatenated into `/llms-full.txt` carries no dangling href.
     */
    data class RenderedDoc(
        val entry: DocEntry,
        val html: String,
        val anchors: Set<String>,
        val markdown: String,
    )

    private val rendered = prepared ?: sources.markdown.mapValues { (slug, markdown) -> renderDoc(slug, markdown, sources.paths) }

    private val groups = GROUPING.map { (name, slugs) -> DocGroup(name, slugs.map { rendered.getValue(it).entry }) }

    /**
     * Replaces the configuration body while keeping the fixed index metadata.
     *
     * [settings] are the public descriptors the body was rendered from: the `help_anchor` of each one becomes the `id`
     * of the element that prints its key, so a link to `/docs/configuration#anchor` lands on that setting (#1392).
     */
    fun withConfiguration(
        settings: List<Map<String, Any>>,
        render: (String) -> String,
    ): DocsCatalog {
        val entry = rendered.getValue(CONFIGURATION_SLUG).entry
        val markdown = render(sources.markdown.getValue(CONFIGURATION_SLUG))
        val settingAnchors = settings.associate { it.getValue("key") as String to it.getValue("help_anchor") as String }
        val doc = renderDoc(CONFIGURATION_SLUG, markdown, sources.paths, settingAnchors).copy(entry = entry)
        return DocsCatalog(sources, rendered + (CONFIGURATION_SLUG to doc))
    }

    /** The grouped docs index for `GET /docs`. */
    fun index(): List<DocGroup> = groups

    /** The memoized render for `GET /docs/{slug}`, or null for an unknown slug. */
    fun render(slug: String): RenderedDoc? = rendered[slug]

    /** The link-rewritten Markdown for `GET /docs/{slug}.md` (173), or null for an unknown slug. */
    fun markdown(slug: String): String? = rendered[slug]?.markdown

    private fun renderDoc(
        slug: String,
        markdown: String,
        packagedPaths: Set<String>,
        settingAnchors: Map<String, String> = emptyMap(),
    ): RenderedDoc {
        val document = PARSER.parse(markdown)
        // #713, before the §A rewrite (order is irrelevant to both: the rewrite descends into
        // [DocPart] children like any parent). A flat 7,000–9,500-element body lays out in full
        // on first paint — seconds of main-thread style-and-layout time for content the reader
        // never has on screen (A.1's audit data). Wrapping each h2-run lets the browser skip
        // the off-screen parts (`content-visibility: auto` in docs.css); scroll, find-in-page
        // and fragment navigation force a part's render per the CSS containment spec.
        wrapDocParts(document)
        // §A rewrite, before rendering: the parsed tree carries the original hrefs.
        document.accept(
            object : AbstractVisitor() {
                override fun visit(link: Link) {
                    link.destination = rewriteHref(link.destination, packagedPaths)
                }
            },
        )

        val seen = mutableMapOf<String, Int>()
        val anchors = mutableSetOf<String>()
        val renderer =
            HtmlRenderer
                .builder()
                .extensions(EXTENSIONS)
                // #190: raw HTML in a doc renders as TEXT. The output reaches `th:utext` in
                // docs/doc.html and doc-public.html — the last place that trusted a file's
                // markup verbatim — and every table the specs need is a Markdown table (the
                // GFM extension above). Measured before the flip (188, the render diff in
                // its evidence): across the 23 packaged docs the only output that changed
                // was three bare placeholders in prose — `<time>`, `<main>`, `<cur>` —
                // which the old renderer had emitted as raw TAGS; they now read as text.
                .escapeHtml(true)
                .sanitizeUrls(slug == CONFIGURATION_SLUG)
                .attributeProviderFactory { HeadingIdProvider(seen, anchors) }
                .attributeProviderFactory { SettingAnchorProvider(settingAnchors, anchors) }
                // #713: renders the [DocPart] wrappers; custom node types have no core
                // rendering, so without this factory the wrapped runs would vanish.
                .nodeRendererFactory { context -> DocPartRenderer(context) }
                .build()
        val html = renderer.render(document)

        var title = slug
        document.accept(
            object : AbstractVisitor() {
                override fun visit(heading: Heading) {
                    if (title == slug && heading.level == 1) title = textOf(heading).ifBlank { slug }
                }
            },
        )
        return RenderedDoc(
            DocEntry(slug, title, groupOf(slug), metaDescription(document)),
            html,
            anchors,
            rewriteMarkdownLinks(markdown, packagedPaths, protectCode = slug == CONFIGURATION_SLUG),
        )
    }

    /**
     * The doc's meta description (073 §C): its first REAL paragraph, flattened to one line
     * and trimmed to the length a search result displays.
     *
     * "First paragraph" naively is the wrong answer here — every spec opens with the
     * `**Status:** … **Owner:** … **Last updated:** …` metadata block, which describes the
     * document's bookkeeping and not its subject. So the scan skips that block by its own
     * marker and skips one-liners (a pointer sentence, a table caption), and takes the first
     * paragraph long enough to be prose. A doc with no such paragraph gets an empty
     * description and the page omits the tag — an absent description is a worse result
     * snippet; a wrong one is a wrong page in the index.
     */
    private fun metaDescription(document: Node): String {
        val paragraphs = mutableListOf<String>()
        document.accept(
            object : AbstractVisitor() {
                override fun visit(paragraph: Paragraph) {
                    paragraphs += paragraphText(paragraph).replace(WHITESPACE, " ").trim()
                }
            },
        )
        val prose =
            paragraphs.firstOrNull { it.length >= MIN_DESCRIPTION_CHARS && !it.startsWith(STATUS_BLOCK_MARKER) }
                ?: return ""
        return truncateToDisplay(prose)
    }

    /**
     * A paragraph's visible text, with line breaks turned back into spaces.
     *
     * Deliberately NOT [textOf], which the heading-slug provider uses: that one ignores
     * `SoftLineBreak`, so a paragraph wrapped mid-sentence in the source comes out with the
     * words on either side of the newline glued together ("how edits becomedrafts", which is
     * what versioning.md's first paragraph produced). Widening [textOf] instead would change
     * the heading ids it feeds, and those are pinned to GitHub's algorithm and to
     * `scripts/docs-audit.sh` — a slug change would 404 every anchor the audit calls live.
     */
    private fun paragraphText(paragraph: Node): String =
        buildString {
            paragraph.accept(
                object : AbstractVisitor() {
                    override fun visit(text: Text) = append(text.literal).let { }

                    override fun visit(code: Code) = append(code.literal).let { }

                    override fun visit(softLineBreak: SoftLineBreak) = append(' ').let { }

                    override fun visit(hardLineBreak: HardLineBreak) = append(' ').let { }
                },
            )
        }

    private fun groupOf(slug: String): String =
        GROUPING.entries.firstOrNull { slug in it.value }?.key
            ?: error("docs-in-app: $slug has no group (checked at init)")

    /**
     * #713: wraps each top-level run from an h2 up to (not including) the next h2 in a
     * [DocPart], leaving the pre-heading preamble (title, status block, first paragraph —
     * what a reader sees first, and where the meta description comes from) unwrapped.
     * A pure tree restructure: every heading keeps its node, its position and the id
     * [HeadingIdProvider] assigns at render, so the anchor contract (`docs-audit.sh`,
     * `DocsLinkRewriteTest`, `llms.txt`, external deep links) is untouched by construction.
     * The section boundaries follow the source's own h2 structure, so the rendered HTML
     * nests exactly where the document already sections itself.
     */
    private fun wrapDocParts(document: Node) {
        val h2s =
            generateSequence(document.firstChild) { it.next }
                .filterIsInstance<Heading>()
                .filter { it.level == 2 }
                .toList()
        for (h2 in h2s) {
            val part = DocPart()
            h2.insertBefore(part)
            var cursor: Node? = h2
            while (cursor != null) {
                val node = cursor
                if (node !== h2 && node is Heading && node.level == 2) break
                val next: Node? = node.next
                node.unlink()
                part.appendChild(node)
                cursor = next
            }
        }
    }

    /** The #713 wrapper node: one h2-run of a doc body, rendered as `<section class="doc-part">`. */
    private class DocPart : CustomBlock()

    /**
     * Renders [DocPart] as a bare `<section class="doc-part">` around the run it wraps. The
     * class carries the skip-render rule (`content-visibility: auto` in `docs.css`); the tag
     * carries no id, no style attribute and no script — the body stays data rendered through
     * `th:utext`, exactly as #190 locked it.
     */
    private class DocPartRenderer(
        private val context: HtmlNodeRendererContext,
    ) : NodeRenderer {
        override fun getNodeTypes(): Set<Class<out Node>> = setOf(DocPart::class.java)

        override fun render(node: Node) {
            context.writer.raw("""<section class="doc-part">""")
            var child = node.firstChild
            while (child != null) {
                val next = child.next
                context.render(child)
                child = next
            }
            context.writer.raw("</section>")
        }
    }

    /**
     * Emits GitHub-compatible heading ids ([githubSlug] + per-document duplicate suffixing,
     * mirroring scripts/docs-audit.sh exactly — the audit and this renderer must agree on
     * what `](file.md#anchor)` resolves to, or an anchor the audit calls live 404s in-product).
     */
    private class HeadingIdProvider(
        private val seen: MutableMap<String, Int>,
        private val emitted: MutableSet<String>,
    ) : AttributeProvider {
        override fun setAttributes(
            node: Node,
            tagName: String,
            attributes: MutableMap<String, String>,
        ) {
            if (node !is Heading) return
            val base = githubSlug(textOf(node))
            if (base.isEmpty()) return
            val id = uniqueHeadingId(base, seen)
            emitted += id
            attributes["id"] = id
        }
    }

    /**
     * #1392: gives the `<code>` that prints a setting's key in key position the id of that setting's `help_anchor`, so
     * a link to `/docs/configuration#anchor` lands on the setting. The key is in key position when the code span is the
     * only content of a heading, or of the first cell of a table body row. The first such place in the document gets the
     * id. It shares [emitted] with [HeadingIdProvider], so no id is written twice. The value reaches the page through the
     * attribute map, which the renderer escapes.
     */
    private class SettingAnchorProvider(
        private val anchors: Map<String, String>,
        private val emitted: MutableSet<String>,
    ) : AttributeProvider {
        override fun setAttributes(
            node: Node,
            tagName: String,
            attributes: MutableMap<String, String>,
        ) {
            val code = node as? Code ?: return
            if (!code.isAKeyAlone()) return
            val anchor = anchors[code.literal] ?: return
            if (emitted.add(anchor)) attributes["id"] = anchor
        }

        /** The code span has no sibling, and its parent is a heading or the first cell of a table body row. */
        private fun Code.isAKeyAlone(): Boolean {
            if (previous != null || next != null) return false
            val parent = parent
            return parent is Heading || (parent is TableCell && !parent.isHeader && parent.previous == null)
        }
    }

    companion object {
        /** The public manual page that incorporates installed configuration. */
        const val CONFIGURATION_SLUG = "configuration"

        private fun loadSources(classLoader: ClassLoader): Sources {
            val resources =
                PathMatchingResourcePatternResolver(classLoader)
                    .getResources("classpath*:docs/*.md")
                    .mapNotNull { resource -> resource.filename?.let { it to resource } }
                    .distinctBy { it.first }
                    .sortedBy { it.first.lowercase() }
            require(resources.isNotEmpty()) { "docs-in-app: no packaged docs on the classpath" }
            val markdown =
                resources.associate { (filename, resource) ->
                    filename.removeSuffix(".md").lowercase() to resource.inputStream.use { it.readBytes().decodeToString() }
                }
            val unknown = markdown.keys - GROUPING.values.flatten().toSet()
            require(unknown.isEmpty()) {
                "docs-in-app: packaged doc(s) $unknown have no index group — grouping is a deliberate edit to GROUPING"
            }
            return Sources(markdown, resources.mapTo(mutableSetOf()) { "docs/${it.first}" })
        }

        /**
         * The canonical public location of the repo (033 §A1): public doc access remains
         * GitHub (owner Decision 2), and the repo is AGPL-public, so every non-packaged
         * relative link target is reachable here. A constant, not config: the docs are
         * version-locked to THIS repository's content.
         */
        const val GITHUB_BLOB_BASE = "https://github.com/msabiransari/datapipelines/blob/main/"

        /** Owner-approved grouping (033 reviewer's answers). Slugs are lowercase filenames minus `.md`. */
        private val GROUPING: Map<String, List<String>> =
            linkedMapOf(
                "Operations manual" to
                    listOf(
                        "deployment",
                        // 075: environments.md sits directly after deployment — it is the page an
                        // org's DevOps engineer reads FIRST (what the two variables are, which
                        // posture a named environment maps onto, how any loader supplies them),
                        // and configuration.md is the key-by-key reference they reach for after it.
                        "environments",
                        "configuration",
                        "auth",
                        "datasources",
                        "key-providers",
                        "observability",
                        // #699: the scheduler is operated like observability: what runs, as whom, and what blocks.
                        "scheduler",
                        "mcp-server",
                    ),
                "Contracts" to
                    listOf(
                        "pipeline-contract",
                        "templates",
                        "versioning",
                        // #10 L1a — the visualization and dashboard documents: a contract, written into versioned,
                        // exported, promoted bodies like a pipeline's.
                        "dashboards",
                        // #1120 — the relay contract: what a host's backend does to carry the four runtime routes, read
                        // beside the dashboard document it completes.
                        "dashboard-relay",
                        "rest-api",
                        "type-system",
                        "enums",
                        "staging",
                        "dag-executor",
                        // 072: the calculator catalog is a contract — a `kind` is written into
                        // versioned, exported, promoted bodies, so it reads beside the pipeline
                        // contract rather than under Reference.
                        "calculators",
                    ),
                "Reference" to
                    listOf("metadata-db", "module-structure", "pipeline-editor", "ui-screens", "roadmap", "readme"),
            )

        private val EXTENSIONS = listOf(TablesExtension.create(), StrikethroughExtension.create())
        private val PARSER: Parser = Parser.builder().extensions(EXTENSIONS).build()

        /** Google truncates a description around 155–160 characters; 155 is the safe display budget. */
        const val DESCRIPTION_MAX_CHARS = 155

        /** Below this a "paragraph" is a pointer line or a caption, not the doc's subject. */
        private const val MIN_DESCRIPTION_CHARS = 60

        /** Every spec opens with this bookkeeping block; it describes the file, not the subject. */
        private const val STATUS_BLOCK_MARKER = "Status:"

        private val WHITESPACE = Regex("""\s+""")

        /**
         * Cut to [DESCRIPTION_MAX_CHARS] at a word boundary — mid-word truncation reads as a
         * broken page in the search result. Text that already fits is returned untouched, so
         * a short first paragraph keeps its full stop instead of gaining an ellipsis.
         */
        internal fun truncateToDisplay(text: String): String {
            if (text.length <= DESCRIPTION_MAX_CHARS) return text
            val head = text.take(DESCRIPTION_MAX_CHARS - 1)
            val cut = head.lastIndexOf(' ')
            return (if (cut > 0) head.take(cut) else head).trimEnd(',', ';', ':', '.', ' ') + "\u2026"
        }

        /** The non-alphanumerics GitHub keeps in heading slugs: underscore, dash, space. */
        private const val SLUG_KEPT_CHARS = "_- "

        /**
         * The GitHub heading-slug algorithm as scripts/docs-audit.sh implements it
         * (033 §A3): lowercase, backticks stripped, alphanumerics plus `_ - <space>` kept,
         * everything else dropped, spaces become dashes. DocsSlugAlgorithmTest pins the two
         * implementations against the same inputs.
         */
        fun githubSlug(heading: String): String {
            val h = heading.trim().replace("`", "").lowercase()
            val out = StringBuilder()
            for (ch in h) {
                if (ch.isLetterOrDigit() || ch in SLUG_KEPT_CHARS) out.append(ch)
            }
            return out.toString().replace(" ", "-")
        }

        /**
         * docs-audit.sh's duplicate-heading rule: the first occurrence of a slug keeps the
         * base, later ones get `-1`, `-2`, … — recorded in [seen] exactly like the audit's
         * per-file pass. Internal for DocsSlugAlgorithmTest (no packaged doc currently HAS a
         * duplicate heading, so this path is only reachable here).
         */
        internal fun uniqueHeadingId(
            base: String,
            seen: MutableMap<String, Int>,
        ): String {
            val n = seen.getOrDefault(base, 0)
            seen[base] = n + 1
            return if (n == 0) base else "$base-$n"
        }

        /**
         * 033 §A1, the two-branch rule: a relative link resolves to a packaged slug, or it
         * is rewritten to the canonical GitHub URL for that path. Absolute URLs and pure
         * in-page anchors pass through; fragments are preserved on both branches (§A3).
         */
        fun rewriteHref(
            href: String,
            packagedPaths: Set<String>,
        ): String {
            if (href.isBlank() || href.startsWith("#")) return href
            if (isAbsolute(href)) return href

            val path = href.substringBefore('#')
            val fragment = if ('#' in href) "#${href.substringAfter('#')}" else ""
            if (path.isBlank()) return href
            val resolved =
                Paths
                    .get("docs")
                    .resolve(path)
                    .normalize()
                    .joinToString("/") { it.toString() }

            return if (resolved in packagedPaths) {
                "/docs/${resolved.removePrefix("docs/").removeSuffix(".md").lowercase()}$fragment"
            } else {
                "$GITHUB_BLOB_BASE$resolved$fragment"
            }
        }

        /**
         * 173 §C.2 — the §A rewrite applied to the Markdown SOURCE rather than the parsed
         * tree, for the raw-Markdown route: every inline link destination goes through
         * [rewriteHref], and a destination that resolved to a packaged slug points at that
         * slug's `.md` route (fragment kept), so a reader of the served text — or an agent
         * following `/llms-full.txt` — lands on Markdown, not on the HTML page. Absolute
         * URLs and in-page anchors pass through exactly as [rewriteHref] passes them. The
         * packaged docs use inline links only (no reference-style definitions); the E2E walk
         * over every served link is what keeps that premise honest.
         */
        internal fun rewriteMarkdownLinks(
            markdown: String,
            packagedPaths: Set<String>,
            protectCode: Boolean = false,
        ): String =
            (if (protectCode) CODE_OR_INLINE_LINK else INLINE_LINK).replace(markdown) { match ->
                val destination = match.groups["destination"]?.value
                if (destination == null) {
                    match.value
                } else {
                    val title = match.groups["title"]?.value.orEmpty()
                    "](" + markdownHref(destination, packagedPaths) + title + ")"
                }
            }

        /** [rewriteHref], then the `.md` route for a packaged slug: `/docs/x#f` becomes `/docs/x.md#f`. */
        internal fun markdownHref(
            href: String,
            packagedPaths: Set<String>,
        ): String {
            val rewritten = rewriteHref(href, packagedPaths)
            if (!rewritten.startsWith(DOCS_ROUTE_PREFIX)) return rewritten
            val path = rewritten.substringBefore('#')
            val fragment = if ('#' in rewritten) "#${rewritten.substringAfter('#')}" else ""
            return "$path$MARKDOWN_SUFFIX$fragment"
        }

        private const val DOCS_ROUTE_PREFIX = "/docs/"
        private const val MARKDOWN_SUFFIX = ".md"

        /** `](destination)` or `](destination "title")` — the inline link tail, destination in group 1. */
        private const val INLINE_LINK_TAIL = """\]\((?<destination>[^)\s]+)(?<title>\s+"[^"]*")?\)"""
        private val INLINE_LINK = Regex(INLINE_LINK_TAIL)
        private const val CODE_SPAN = """(?<!`)(`+)(?!`)[^\n]*?(?<!`)\1(?!`)"""
        private val CODE_OR_INLINE_LINK = Regex("$CODE_SPAN|$INLINE_LINK_TAIL")

        /** Absolute links (web, mail) pass the rewrite untouched. */
        private fun isAbsolute(href: String): Boolean {
            val lower = href.lowercase()
            return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")
        }

        /** The visible text of a node (heading titles, slug sources). */
        private fun textOf(node: Node): String =
            buildString {
                node.accept(
                    object : AbstractVisitor() {
                        override fun visit(text: Text) {
                            append(text.literal)
                        }

                        override fun visit(code: Code) {
                            append(code.literal)
                        }
                    },
                )
            }
    }
}
