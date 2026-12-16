package co.datapipelines.web.ui

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File
import kotlin.text.RegexOption.IGNORE_CASE

/**
 * The script-node rename's whole-tree vocabulary guard (the script-node-rename lane, owner
 * ruling 2026-10-20): the product noun for the JSONata/JavaScript node is SCRIPT everywhere;
 * TRANSFORM survives ONLY in the senses this file's allowlist names.
 *
 * The scan reads every text source the git index tracks (`git ls-files`), so an untracked
 * scratch file, a build output or a lane worktree is never the tree (#640), and fails on any
 * line containing `transform` that neither
 *
 *   - matches one of the GLOBAL exemptions (the same line shape everywhere in the tree), nor
 *   - lives in a file matched by a [PATH_EXEMPTIONS] entry whose per-line regex admits it.
 *
 * CSS is scanned too: only CSS property declarations, transition values and
 * named property comments are admitted there, alongside global exemptions.
 *
 * Each entry carries its reason. An entry that no longer matches any line is a STALE entry and
 * fails the suite — the allowlist cannot quietly grow hairs that nothing justifies any more.
 * A scanned-file floor and a matcher self-check keep the scan itself honest.
 *
 * The senses, stated:
 *
 *   - **The design record** `transform-nodes design §N` — the record's file name is its date
 *     and the store cites the path; the citation is immutable.
 *   - **English** — "transformation/transformed/transforming/transformer(s)": the verb, the
 *     JCE cipher's `TRANSFORMATION`, the calculators ("pre-execution transformers"), the
 *     dashboards' `WebDashboardTransformer`; and, phrase by phrase, the bare verb in marketing
 *     copy (what dbt does, a demo manifest's preparation step, the login's Connect / Transform /
 *     Deliver).
 *   - **The rename's own name** — `TRANSFORM→SCRIPT` in the docs and the refusal messages.
 *   - **Removed-key machinery** — `datapipelines.transform.*`, `checkRemovedTransformKeys`,
 *     `REMOVED_TRANSFORM_KEY_SUFFIXES`, `transformLegacyKeysSet`: the refusal names the old
 *     keys BY NAME (§7, no alias).
 *   - **The visualization block** — a visualization pins a TEMPLATE; the pin's wire key is
 *     `transform` and the error code is `transform_binding_invalid`. The visualization module,
 *     its web half, its templates, its tests and the dashboards refresh stage keep that
 *     vocabulary by the owner's block decision. Elsewhere (the MCP schema and docs, §7.6, the
 *     skill) the block's key, `transform.template`/`transform.inputs`, its pin, its output and the
 *     refresh stage are admitted phrase by phrase, so the node noun in the same file stays red (#640).
 *   - **CSS** — the `transform:` property, the SVG `transform` attribute, the pan/zoom/drawer
 *     geometry notes and the shell's "transform and opacity only" motion.
 *   - **Frozen history** — the V33/V36/V47 migrations, the `chk_transform_blocks` pre-V50
 *     constraint name, the migration tests' pre-state rows, the research snapshots.
 *   - **The sample-data fence** — `site/demo/manifest-*.json`'s `transform` key names a
 *     dataset's derivation step for the fenced `scripts/sample-data*` builds.
 *   - **Iceberg partition transforms** — a managed lake table's partition intent names Apache
 *     Iceberg's own transforms (identity, year/month/day/hour, bucket, truncate) under the body key
 *     `partition[].transform` (dp-lake design record §5.1 and §8 step 4, #798): the lake
 *     definitions package, `docs/lake.md`, and the append's `Truncate*` classes that apply Iceberg's own
 *     `truncate` to refuse a value its partition cannot hold (#967), and the append's sort-order check,
 *     which refuses a sort field whose Iceberg transform is not identity (#968 D6), and compaction's
 *     fixtures, which declare an identity-partitioned table through that body key (#969), and the
 *     compaction type fixtures, which list every partition transform Iceberg admits per type (#1264).
 *   - **XSLT XML element** — the #461 source guard recognizes `xsl:transform`; only its
 *     exact regex declaration is admitted, never the script-node noun beside it.
 */
class ScriptVocabularyGuardTest {
    @Test
    fun `no line outside the allowlist carries the old noun`() {
        val scanned = scanTargets()
        println("Vocabulary scan: ${scanned.size} files (floor $SCAN_FLOOR)")
        if (scanned.size < SCAN_FLOOR) {
            fail("the scan saw only ${scanned.size} files (floor $SCAN_FLOOR) — the walk is broken")
        }
        val violations = mutableListOf<String>()
        val entryHits = mutableMapOf<String, Int>()
        for (file in scanned) {
            val relative = file.relativeTo(repoRoot()).invariantSeparatorsPath
            val entries = PATH_EXEMPTIONS.filter { it.first.containsMatchIn(relative) }
            val lines = file.readLines()
            lines.forEachIndexed { index, line ->
                if (!OLD_NOUN.containsMatchIn(line)) return@forEachIndexed
                val admitted =
                    GLOBAL_EXEMPTIONS.any { it.containsMatchIn(line) } ||
                        entries.any { it.second.containsMatchIn(line) }
                if (admitted) {
                    entries.forEach { entryHits.merge(it.first.pattern, 1, Int::plus) }
                } else {
                    violations += "$relative:${index + 1}: ${line.trim().take(160)}"
                }
            }
        }
        val stale = PATH_EXEMPTIONS.filter { (entryHits[it.first.pattern] ?: 0) == 0 }
        if (stale.isNotEmpty()) {
            violations += stale.map { "STALE allowlist entry (matches no line): ${it.first.pattern} — ${it.third}" }
        }
        if (violations.isNotEmpty()) {
            fail(
                "${violations.size} unclassified `transform` line(s); every line is either renamed, " +
                    "an allowlisted sense, or a miss:\n" + violations.joinToString("\n"),
            )
        }
    }

    @Test
    fun `the matcher itself sees the shapes a future miss would take`() {
        for (shape in listOf(
            "TRANSFORM nodes evaluate",
            "val transformPins",
            "type: \"TRANSFORM\"",
            "transform binding invalid",
            "the transform pin",
            "a transform node",
        )) {
            if (!OLD_NOUN.containsMatchIn(shape)) fail("the matcher cannot see: $shape")
        }
        for (allowed in listOf(
            "transform-nodes design §9.3",
            "a silent transformation",
            "pre-execution transformers",
            "TRANSFORM→SCRIPT node-type rename",
            "datapipelines.transform.pool-size",
            "checkRemovedTransformKeys",
            "TRANSFORM_BINDING_INVALID",
            "| `chart.transform.output_unknown` | several inputs",
            "TRANSFORM_STAGE",
            "TRANSFORMATION = \"AES/GCM/NoPadding\"",
            "visualizations whose `transform.template` pins the version",
            "`transform.inputs`' keys",
        )) {
            if (!GLOBAL_EXEMPTIONS.any { it.containsMatchIn(allowed) }) {
                fail("a global exemption should admit: $allowed")
            }
        }
        for ((path, line) in ADMITTED) {
            if (!admittedByPath(path, line)) fail("a path entry should admit $path: $line")
        }
        for ((path, line) in NOT_ADMITTED) {
            if (admittedByPath(path, line) || GLOBAL_EXEMPTIONS.any { it.containsMatchIn(line) }) {
                fail("the node noun must stay red in $path: $line")
            }
        }
    }

    private fun admittedByPath(
        path: String,
        line: String,
    ): Boolean = PATH_EXEMPTIONS.any { (selector, admits) -> selector.containsMatchIn(path) && admits.containsMatchIn(line) }

    private fun scanTargets(): List<File> {
        val extensions =
            setOf(
                "kt",
                "kts",
                "java",
                "md",
                "html",
                "js",
                "mjs",
                "json",
                "yml",
                "yaml",
                "sql",
                "properties",
                "toml",
                "sh",
                "txt",
                "xml",
                "css",
            )
        val root = repoRoot()
        return trackedPaths(root)
            .filter { p ->
                p.substringAfterLast('/').substringAfterLast('.', "") in extensions &&
                    !p.startsWith("modules/visualization/") &&
                    !p.startsWith("docs/superpowers/") &&
                    !p.startsWith("static/vendor/") &&
                    !p.startsWith("modules/web/src/main/resources/static/vendor/") &&
                    !p.startsWith("scripts/sample-data") &&
                    !p.contains("/overview/")
            }.map { File(root, it) }
            // a tracked path deleted in the working tree has nothing to read
            .filter { it.isFile && it.length() < 4_000_000 }
    }

    /** The index's paths, NUL-separated so no file name is quoted or split; a git failure fails the suite. */
    private fun trackedPaths(root: File): List<String> {
        val errors = File.createTempFile("vocabulary-guard-git", ".err")
        try {
            val process =
                ProcessBuilder("git", "ls-files", "-z")
                    .directory(root)
                    .redirectError(ProcessBuilder.Redirect.to(errors))
                    .start()
            val listing = process.inputStream.bufferedReader().readText()
            val exit = process.waitFor()
            if (exit != 0) fail("git ls-files exited $exit in $root: ${errors.readText().trim()}")
            return listing.split('\u0000').filter { it.isNotEmpty() }
        } finally {
            errors.delete()
        }
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return requireNotNull(dir) { "repository root not found" }
    }

    private companion object {
        private val OLD_NOUN = Regex("transform", setOf(IGNORE_CASE))

        /** The floor is the count of tracked text files the walk saw at the rename (2026-10-20). */
        private const val SCAN_FLOOR = 2_500

        private const val XSLT_POLICY_PATH = "modules/app/src/test/kotlin/co/datapipelines/config/SpringAdvisoryPolicy.kt"
        private const val XSLT_POLICY_LINE =
            "private val XSLT = Regex(\"\"\"(?i)\\b(?:XsltView(?:Resolver)?|XSLT)\\b|" +
                "<\\s*xsl:(?:stylesheet|transform)\\b|\\btext/xsl\\b\"\"\")"

        /** Line shapes admitted EVERYWHERE, each naming the sense it protects. */
        private val GLOBAL_EXEMPTIONS =
            listOf(
                Regex("transform-nodes"), // the design record's immutable path/name, cited everywhere
                Regex("transformation", setOf(IGNORE_CASE)), // English noun + the JCE cipher's TRANSFORMATION
                Regex("no-transform"), // the HTTP Cache-Control response directive (RFC 9111): a hop must not transform an answer
                Regex("transformed|transforming", setOf(IGNORE_CASE)), // English verb forms
                Regex("transformer", setOf(IGNORE_CASE)), // WebDashboardTransformer, the calculators, panelTransform writers
                Regex("TRANSFORM→SCRIPT"), // the rename's own name, in docs and refusals
                Regex("chk_transform_blocks"), // the V33 constraint's pre-V50 name (history)
                Regex("datapipelines\\.transform"), // the removed-key refusal names the old tree
                Regex("checkRemovedTransformKeys|REMOVED_TRANSFORM_KEY_SUFFIXES|transformLegacyKeysSet"),
                Regex("TRANSFORM_BINDING_INVALID|transform_binding_invalid"), // the visualization code
                Regex("chart\\.transform\\.output_unknown"), // the chart save rule's `details.reason` (#860)
                Regex("`transform\\.(?:template|inputs)`"), // the visualization block's pin and inputs keys (#640)
                Regex("TRANSFORM_STAGE|stage:\\s*\"transform\"|\"transform\\.failed\"|\"transform\\.status\""), // the refresh stage
                Regex("^\\s*\\| 2026-"), // a docs ledger row records the vocabulary of its day (append-only history)
            )

        /**
         * Path → (path selector, per-line regex, reason). A file matching the selector may carry
         * `transform` only on lines the regex admits; everything else in it is red.
         */
        private val PATH_EXEMPTIONS: List<Triple<Regex, Regex, String>> =
            listOf(
                Triple(
                    Regex("web/pipelines/PromotionStepFamilies\\.kt$"),
                    Regex("VisualizationReleaseProvider\\.transformPin\\("),
                    "#523 — the chart family's port reads a chart body's `transform.template` pin through its release provider",
                ),
                Triple(
                    Regex("integration/PromotionTreeWalkFixtures\\.kt$"),
                    Regex("\"transform\": \\{\"template\""),
                    "#523 A26 — a chart document written for dev's route carries the visualization block's wire key, the template it pins",
                ),
                Triple(
                    Regex("web/parity/ParityScene\\.kt$|promotion-parity/base\\.json$"),
                    Regex("\\\\\"transform\\\\\":\\{\\\\\"template\\\\\"|^\\s*\"transform\" : \\{$"),
                    "#1290 — the parity scene's chart and its recorded push: the visualization block's wire key, the template it pins",
                ),
                Triple(
                    Regex("integration/DashboardLookupTransferE2eTest\\.kt$"),
                    Regex("\"transform\\.template\"|\"transform\":"),
                    "#1234 — the bundled chart of a lookup dashboard: the block's wire key and the pin's failure path",
                ),
                Triple(
                    Regex("integration/PromotionStepReceiveIntegrationTest\\.kt$"),
                    Regex("putObject\\(\"transform\"\\)"),
                    "#523 A26 — a hand-made chart entry writes the visualization block's wire key, the template it pins",
                ),
                Triple(
                    Regex("ui/ScriptVocabularyGuardTest\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the guard itself names every sense it protects",
                ),
                Triple(
                    Regex("^${Regex.escape(XSLT_POLICY_PATH)}$"),
                    Regex("^\\s*${Regex.escape(XSLT_POLICY_LINE)}$"),
                    "the XSLT XML element in the #461 security guard's exact declaration",
                ),
                // Match the whole line so a property cannot hide a retired identifier beside it.
                // Include text-transform and transition continuations; pin existing prose phrase by phrase.
                Triple(
                    Regex("\\.css$"),
                    Regex(
                        "^(?:(?!transform).|(?<![\\w.-])(?:(?:text-)?transform\\s*:|" +
                            "transform-(?:origin|box|style)\\s*:|" +
                            "transition(?:-property)?\\s*:(?:(?!transform)[^;])*(?<![\\w-])transform(?![\\w-])|" +
                            "will-change\\s*:(?:(?!transform)[^;])*(?<![\\w-])transform(?![\\w-])|transform/opacity\\b)|" +
                            "^\\s*transform(?=\\s+var\\(--(?:duration|site-motion)-)|" +
                            "transform anywhere; the word itself carries the state, never colour alone\\)\\. \\*/|" +
                            "TRANSFORM and OPACITY only: neither is laid|" +
                            "no ancestor's overflow, transform or z-index can reach it\\.)*$",
                        setOf(IGNORE_CASE),
                    ),
                    "the CSS transform property (#663)",
                ),
                Triple(
                    Regex("^tests/browser-tests/src/test/kotlin/co/datapipelines/browser/ScopedStylesheetBrowserTest\\.kt$"),
                    Regex("^(?:(?!transform).|(?<![\\w-])transform-origin(?![\\w-]))*$", setOf(IGNORE_CASE)),
                    "the CSS transform-origin property's name, in #1065 B1's closed list of the page's height-bound properties",
                ),
                Triple(
                    Regex("^docs/dashboards\\.md$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the visualization block: a visualization pins a TEMPLATE through the `transform` key",
                ),
                Triple(
                    Regex("^modules/lake/src/(?:main|test)/kotlin/co/datapipelines/lake/definitions/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "Iceberg partition transforms: the lake definition body's partition[].transform (#798)",
                ),
                Triple(
                    Regex("^modules/lake/src/(?:main|test)/kotlin/co/datapipelines/lake/append/Truncate[A-Za-z]*\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "Iceberg partition transforms: the append's truncate partition refusal calls Iceberg's own function (#967)",
                ),
                Triple(
                    Regex("^modules/lake/src/\\w+/kotlin/co/datapipelines/lake/append/(?:ParquetAppendWriter|AppendOrderTest)\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "Iceberg sort-order transforms: the append refuses a sort field whose Iceberg transform is not identity (#968 D6)",
                ),
                Triple(
                    Regex(
                        "^(?:modules/lake/src/test/kotlin/co/datapipelines/lake/maintenance/compaction/CompactionRewriteIntegrationTest" +
                            "|tests/integration-tests/src/test/kotlin/co/datapipelines/integration/ManagedLakeCompactionE2eTest)\\.kt$",
                    ),
                    Regex("\"transform\"\\s*(?:to|:)\\s*\"identity\""),
                    "Iceberg partition transforms: compaction's fixtures declare an identity partition in the definition body (#969)",
                ),
                Triple(
                    Regex("^modules/lake/src/test/kotlin/co/datapipelines/lake/maintenance/compaction/CompactionTypeFixtures\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "Iceberg partition transforms: compaction's type fixtures pair each type with every transform Iceberg admits (#1264)",
                ),
                Triple(
                    Regex("^docs/lake\\.md$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "Iceberg partition transforms in the managed lake's definition body (#798)",
                ),
                Triple(
                    Regex("^docs/pipeline-editor\\.md$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the editor's pan/zoom CSS transform notes",
                ),
                Triple(
                    Regex("^docs/semantic-layer-research\\.md$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "research: dbt (the Transform acquisition) and the semantic-layer sense",
                ),
                Triple(
                    Regex("^docs/research/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "historical exception-audit snapshots citing class names as they were",
                ),
                Triple(
                    Regex("^docs/pipeline-contract\\.md$"),
                    Regex("the transform|transform's|transform pin|transform template", setOf(IGNORE_CASE)),
                    "the visualization §13.21/§13.22 rows (the block pin) — a future node noun stays red here",
                ),
                Triple(
                    Regex(
                        "^modules/(?:dependency-contract/src/|application/src/test/(?:kotlin/co/datapipelines/application/" +
                            "dependencies/|resources/dependencies/release-goldens/))",
                    ),
                    Regex("TRANSFORM_TEMPLATE|transform\\.template|/transform/template"),
                    "the visualization block pin as the dependency-graph record's §6/§11.1 edge (#868): the TRANSFORM_TEMPLATE " +
                        "token, the `transform.template` path and its JSON pointer — a node noun stays red here",
                ),
                Triple(
                    Regex(
                        "^(?:docs/rest-api\\.md$|modules/web/src/test/(?:kotlin/co/datapipelines/web/dependencies/|" +
                            "resources/dependencies/goldens/)|tests/integration-tests/src/test/kotlin/co/datapipelines/" +
                            "integration/DependenciesGoldenE2eTest\\.kt$)",
                    ),
                    Regex("TRANSFORM_TEMPLATE|transform\\.template|/transform/template|\"transform\":"),
                    "the same edge on the dependency tree routes (#875 G4): REST §25's relationship list, the projection test, " +
                        "the enveloped goldens and the visualization the golden fixture authors — a node noun stays red here",
                ),
                Triple(
                    Regex("^modules/web/src/(?:main/resources/static/js/dependencies/|test/js/dependencies-)"),
                    Regex("TRANSFORM_TEMPLATE|transform\\.template|\"Transform template\""),
                    "the same edge in the Dependencies pane client (#876 G6): the §11.1 token and its label, worded as the " +
                        "visualization release dialog words the block's pin (\"The transform template this release locks\")",
                ),
                Triple(
                    Regex("^modules/application/src/main/kotlin/co/datapipelines/application/dependencies/visualization/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the visualization family's native release provider (#873 G2) reads the block's `transform` pin as its one edge",
                ),
                Triple(
                    Regex(
                        "^modules/application/src/test/kotlin/co/datapipelines/application/dependencies/" +
                            "(?:ArtifactReleaseProvidersPostgresTest|ReleaseArtifactSeed)\\.kt$",
                    ),
                    Regex("transform(?: pin|s? template|-template|\\.template|-free| = |: Pair)|TransformBinding"),
                    "the native release providers' database suite and its seed (#873 G2, moved beside the providers): the " +
                        "block's pin, phrase by phrase — a node noun stays red here",
                ),
                Triple(
                    Regex(
                        "^modules/web/src/(?:main|test)/kotlin/co/datapipelines/web/release/" +
                            "(?:VisualizationReleaseParticipant|ReleaseConfiguration|ReleaseArtifactSeed|" +
                            "TemplateProviderParityPostgresTest|ArtifactRootGraph|ReleaseAliasParityTest|" +
                            "ReleaseCoordinatorArtifactRootsTest)\\.kt$",
                    ),
                    Regex("transform(?: pin|s? template|-template|\\.template|-free| = |: Pair)|TransformBinding|_transform\\.sql"),
                    "the visualization release participant, its provider's wiring and their fixtures (#873 G2): the block's pin, " +
                        "phrase by phrase — a node noun stays red here",
                ),
                Triple(
                    Regex(
                        "^tests/integration-tests/src/test/kotlin/co/datapipelines/integration/" +
                            "(?:FamilyRootsFixture|FamilyRootsReleaseCascadeE2eTest|FamilyRootsAuditE2eTest|" +
                            "RestoreOutboundPinsE2eTest|TemplateImportClosureE2eTest)\\.kt$",
                    ),
                    Regex("transform\\.template|transform template|\"transform\":"),
                    "the #873 release and restore closures over a visualization (G2): the block's pin, its wire path and its JSON " +
                        "key — a node noun stays red here",
                ),
                Triple(
                    Regex(
                        "^modules/(?:application/src/test/kotlin/co/datapipelines/application/" +
                            "(?:dependencies/Incoming(?:BoundedQuery|ConformancePostgres)Test|" +
                            "templates/TemplateUsageTest)|mcp-server/src/test/kotlin/co/datapipelines/mcp/ScannedIncomingRows|" +
                            "web/src/test/kotlin/co/datapipelines/web/incoming/(?:CompleteAnswerSeed|IncomingCompleteAnswerTest|" +
                            "IncomingParityCorpus))\\.kt$",
                    ),
                    Regex("transform(?: pins| = |: Pair|\\.template)|TransformBinding"),
                    "the #877 inverse arms' seeds and fixtures (G7): a visualization version's block pin, its stored path and " +
                        "its binding class — a node noun stays red here",
                ),
                Triple(
                    Regex("^docs/rest-api\\.md$"),
                    Regex("transform pin|transform template|the transform|transform,|transform`", setOf(IGNORE_CASE)),
                    "the visualization/dashboard rows and the runtime stage list (the block)",
                ),
                Triple(
                    Regex("^modules/app/src/main/kotlin/co/datapipelines/config/(?:ConfigValidator|ScriptRules)\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the removed-key refusal machinery NAMES the old keys by design (§7, no alias)",
                ),
                Triple(
                    Regex("^modules/app/src/test/kotlin/co/datapipelines/config/ConfigValidatorTest\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the refusal tests pin the old keys' refusal BY NAME",
                ),
                Triple(
                    Regex("^modules/app/src/main/kotlin/co/datapipelines/logging/RedactingConverter\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "Logback's CompositeConverter.transform override",
                ),
                Triple(
                    Regex("^modules/app/src/main/resources/db/migration/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "frozen migrations (V33/V36/V47) are immutable history",
                ),
                Triple(
                    Regex("^modules/datasources/.*(?:RefusedPropertyKeys|DialectRefusalSetsTest)\\.kt$"),
                    Regex("propertiestransform"),
                    "the refused JDBC datasource property spelling",
                ),
                Triple(
                    Regex("^modules/templates/src/test/kotlin/co/datapipelines/templates/(ScriptBlocks|TypedTemplates)MigrationTest\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the V33→V50 constraint-rename history in the migration tests",
                ),
                Triple(
                    Regex("^modules/pipeline-contract/src/test/resources/examples/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "worked-example fixture prose uses the verb",
                ),
                Triple(
                    Regex("^modules/application/.*dashboards/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the dashboards refresh stage (the block's `transform` stage and TRANSFORM_STAGE)",
                ),
                Triple(
                    Regex("^modules/web/src/main/kotlin/co/datapipelines/web/dashboards/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the dashboards runtime resolves the visualization's transform pin (the block)",
                ),
                Triple(
                    Regex("^modules/web/src/test/kotlin/co/datapipelines/web/dashboards/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the dashboards runtime tests' block fixtures",
                ),
                Triple(
                    Regex("^modules/web/src/main/kotlin/co/datapipelines/web/visualizations/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the visualization block's web half (body key `transform`, pins, exports)",
                ),
                Triple(
                    Regex("^modules/web/src/test/kotlin/co/datapipelines/web/visualizations/"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the visualization block's web-half tests (body key `transform`)",
                ),
                Triple(
                    Regex("web/ui/Visualization\\w*\\.(kt)$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the visualization lifecycle models (the block's TransformBinding)",
                ),
                Triple(
                    Regex("partials/visualization-"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the visualization partials render the block's pin",
                ),
                Triple(
                    Regex("^modules/web/src/main/resources/site/demo/"),
                    Regex("\"transform\"\\s*:", setOf(IGNORE_CASE)),
                    "sample-data fence metadata: the manifest's derivation-step key",
                ),
                Triple(
                    Regex("^modules/web/src/test/js/dashboard-runtime\\.test\\.mjs$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the refresh-stage fixture (the block's stage value)",
                ),
                Triple(
                    Regex(
                        "browser/(?:DashboardFilters|DashboardFiltersShots|DashboardParametersPane|DataTable|" +
                            "MobileShell|PipelineEditorStartMarker|ShellFeel|BrowserResourceRow)BrowserTest\\.kt$",
                    ),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the drawer/panel CSS transform, the geometry notes, and the row's never-rotating glyph reading (#701)",
                ),
                Triple(
                    Regex("browser/(?:Dependencies(?:Dashboard|Visualization)BrowserTest|DependencyPaneBrowserSuite)\\.kt$"),
                    Regex("\"transform\"|\"Transform template\"|chart with no transform"),
                    "the Dependencies pane's browser classes (#876 G6): the pane's TRANSFORM_TEMPLATE label, a chart whose block " +
                        "pins no template (the empty leaf) and the visualization body's `transform` key — a node noun stays red",
                ),
                Triple(
                    Regex("integration/DashboardErrorReferenceE2eTest\\.kt$"),
                    Regex("\"transform\":\\{\"template\"|shouldBe \"transform\"|The visualization's transform refused its input"),
                    "the error reference walk's pinned-template fixture (#1127): the visualization body's `transform` key, " +
                        "the refresh stage's wire value and that stage's fixed sentence — never the node noun",
                ),
                Triple(
                    Regex("browser/DraftDashboardDependenciesBrowserTest\\.kt$"),
                    Regex("\"transform\"", setOf(IGNORE_CASE)),
                    "the visualization body's `transform` key (the block)",
                ),
                Triple(
                    Regex(
                        "integration/(?:DashboardRuntimeE2eTest|VisualizationTransferE2eTest|VisualizationLifecycleE2eTest|" +
                            "VisualizationReleaseCascadeFixtures|DependencyGuardsE2eTest)\\.kt$",
                    ),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the block fixtures: TRANSFORM_PIN_BOARD/VIZ_TRANSFORM and the `transform` body key",
                ),
                Triple(
                    Regex("integration/ScriptNodeMigrationTest\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the V50 migration test's pre-state: stored TRANSFORM rows are the fixture; the rename is the assertion",
                ),
                Triple(
                    Regex("pipeline-contract/src/test/kotlin/co/datapipelines/pipeline/PipelineDeserializerTest\\.kt$"),
                    Regex("TRANSFORM"),
                    "the no-alias refusal test names the old wire value by design; the alias arm plant goes red on it",
                ),
                Triple(
                    Regex("config/ScriptKeyRefusalStartupTest\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the boot refusal test sets a stale datapipelines.transform key and asserts the operator-facing refusal",
                ),
                Triple(
                    Regex("integration/(?:FlywayMigrationIntegrationTest|KeysV2MigrationTest)\\.kt$"),
                    Regex("transform", setOf(IGNORE_CASE)),
                    "the V33 pre-state rows and the migration's immutable filename",
                ),
                // The visualization block's kept senses outside the visualization module (#640): the key, its pin,
                // its output and the dashboards refresh stage. Each regex names the restored phrase, so a node noun
                // in the same file stays red (the self-test's NOT_ADMITTED cases).
                Triple(
                    Regex("^docs/mcp-server\\.md$"),
                    Regex("\"transform\": \\{|inputs, transform, config|transform pin's contract|column of the transform's output"),
                    "the visualization tools' rows: the document's `transform` key, its pin and its output",
                ),
                Triple(
                    Regex("mcp/VisualizationsTools\\.kt$"),
                    Regex("\"transform\": \\{\"type\"|inputs, transform, \"|transform pin's contract|column of the transform's output"),
                    "the visualization write schema's `transform` property is the reader's DOCUMENT_KEYS entry",
                ),
                Triple(
                    Regex("^docs/auth\\.md$"),
                    Regex("the transform pin RELEASED|the transform run WITHOUT"),
                    "§7.6's visualization.release row (the block's pin) and dashboard.execute row (the refresh stage)",
                ),
                Triple(
                    Regex("^modules/authorization/src/main/resources/auth-contracts/v1/system-baseline\\.json$"),
                    Regex("the transform pin RELEASED|the transform run WITHOUT"),
                    "#1284 — the frozen §7.6 baseline copies visualization.release and dashboard.execute verbatim",
                ),
                Triple(
                    Regex("^docs/versioning\\.md$"),
                    Regex("its transform pin RELEASED|the transform pins of any pushed visualization|visualization's transform template"),
                    "the visualization release gate, the transfer closure and the #873 release/restore closures (the block's pin)",
                ),
                Triple(
                    Regex("^docs/ui-screens\\.md$"),
                    Regex(
                        "the transform pin with its status|the transform pin not released|" +
                            "transform and opacity only|Motion is `transform` on the drawers|Connect / Transform / Deliver",
                    ),
                    "the visualization tab's Overview and release dialog (the block's pin); the shell's motion " +
                        "(CSS, kept sense 1); the login companion's workflow verb (kept sense 3)",
                ),
                Triple(
                    Regex("^docs/module-structure\\.md$"),
                    Regex("its DRAFT transform pins"),
                    "the visualization module's release cascade (the block's pin)",
                ),
                Triple(
                    Regex("executor/RefreshAbortFlags\\.kt$"),
                    Regex("a pending transform,"),
                    "the dashboards refresh stage",
                ),
                Triple(
                    Regex("web/(?:config/VisualizationConfiguration|templates/TemplateLifecycleConfiguration)\\.kt$"),
                    Regex("a DRAFT transform pin|the visualizations' transform pins"),
                    "the visualization release cascade and the template in-use guard (the block's pin)",
                ),
                Triple(
                    Regex("(?:resources/skill|resources/docs-golden)/dashboards\\.md$"),
                    Regex("the transform's output"),
                    "the skill's dashboards page: a binding names a column of the block's output",
                ),
                Triple(
                    Regex("(?:resources/skill|resources/docs-golden)/dashboards-errors\\.md$"),
                    Regex(
                        "stage `transform`: `dashboard\\.runtime\\.dependency_missing`|" +
                            "source and transform OPEN, budget and timeout closed|" +
                            "The visualization's transform refused its input",
                    ),
                    "the dashboards error reference: the visualization_status frame's stage column and its " +
                        "fixed sentences name the refresh stage's own stage values (kept sense, #640)",
                ),
                Triple(
                    Regex("ui/site/SiteHandTypedCountsGuardTest\\.kt$"),
                    Regex("\"viewBox\", \"transform\""),
                    "the SVG `transform` attribute is layout geometry (kept sense 1)",
                ),
                Triple(
                    Regex(
                        "^modules/js-rendered/src/(?:main/resources/co/datapipelines/jsrendered/engine/30-write-dom\\.js|" +
                            "test/js/(?:geometry\\.js|writers\\.test\\.mjs))$",
                    ),
                    Regex("\\[\"transform\", \"rotate\\(|\"font-weight\", \"transform\"|the writer's transform does"),
                    "the chart engine's SVG `transform` attribute (a rotated label) and its tests (kept sense 1; #985)",
                ),
                Triple(
                    Regex(
                        "^(?:modules/web/src/(?:main/resources/static/js/datapipelines-chart-interactions\\.js|" +
                            "test/js/chart-marks\\.test\\.mjs)|" +
                            "tests/browser-tests/src/test/kotlin/co/datapipelines/browser/ChartMarkLookupBrowserTest\\.kt)$",
                    ),
                    Regex("(?:set|get|remove)Attribute\\((?:\"transform\"|\\\\\"transform\\\\\")|\"transform\", \"translate\\("),
                    "the chart interaction layer's SVG `transform` attribute (a moved slice) and its tests (kept sense 1; #1052)",
                ),
                Triple(
                    Regex("^modules/application/src/test/kotlin/co/datapipelines/application/charts/ChartJudgeEngineTest\\.kt$"),
                    Regex("TemplatePin\\.Transform|\"transform\":\\{\"template\""),
                    "the judge's engine suite (#986): a chart document's block pin and its wire key — a node noun stays red here",
                ),
                Triple(
                    Regex("static/js/shell\\.js$"),
                    Regex("transform and opacity only"),
                    "the swap's CSS motion (kept sense 1)",
                ),
                Triple(
                    Regex("(?:static/js/pipeline-editor/graph\\.js|templates/pipelines/editor\\.html)$"),
                    Regex("pan/zoom transform|before transforms\\."),
                    "the canvas's CSS pan/zoom transform (kept sense 1)",
                ),
                Triple(
                    Regex("(?:ui/site/SitePages\\.kt|templates/site/compare-dbt\\.html)$"),
                    Regex("dbt transforms"),
                    "the marketing comparison's English verb: what dbt does (kept sense 3)",
                ),
                Triple(
                    Regex("templates/site/demo-data\\.html$"),
                    Regex("the URL, the transform, the licence"),
                    "a demo manifest's provenance names its data-preparation step (kept sense 3)",
                ),
                Triple(
                    Regex("templates/login\\.html$"),
                    Regex("<b>Transform</b><small>Reusable logic</small>"),
                    "the login companion's Connect / Transform / Deliver workflow verb (kept sense 3)",
                ),
            )

        /** Restored kept-sense lines (#640, #663) a path entry must admit — path to line. */
        private val ADMITTED =
            listOf(
                "modules/dependency-contract/src/main/kotlin/co/datapipelines/dependencies/Vocabularies.kt" to
                    "    TRANSFORM_TEMPLATE(FamilyKey.VISUALIZATION, FamilyKey.TEMPLATE),",
                "modules/web/src/main/resources/static/js/dependencies/tree-view.js" to
                    "    TRANSFORM_TEMPLATE: \"Transform template\",",
                "tests/browser-tests/src/test/kotlin/co/datapipelines/browser/DependenciesVisualizationBrowserTest.kt" to
                    "    fun `a chart with no transform is the empty leaf`() {",
                XSLT_POLICY_PATH to "    $XSLT_POLICY_LINE",
                "guard.css" to "transform: translateX(0);",
                "guard.css" to "text-transform: uppercase;",
                "guard.css" to "    transform var(--duration-fast) var(--ease-out);",
                "guard.css" to "/* TRANSFORM and OPACITY only: neither is laid",
                "guard.css" to "   transform anywhere; the word itself carries the state, never colour alone). */",
                "guard.css" to " * no ancestor's overflow, transform or z-index can reach it. Where the Popover API is",
                "guard.css" to "transition: transform 120ms ease;",
                "guard.css" to "will-change: transform;",
                "guard.css" to "/* transform/opacity only */",
                "guard.css" to "/* Transform/opacity only */",
                "guard.css" to "transform-origin: center; transform-box: fill-box; transform-style: preserve-3d;",
                "guard.css" to "transition-property: opacity, transform;",
                "guard.css" to "@keyframes slide { to { transform: translateX(0); } }",
                "docs/mcp-server.md" to "      \"transform\": {",
                "docs/mcp-server.md" to "the WORKING version's full document (renderer, inputs, transform, config, bindings)",
                "modules/mcp-server/src/main/kotlin/co/datapipelines/mcp/VisualizationsTools.kt" to
                    "    \"transform\": {\"type\": \"object\", \"description\": \"Optional\"",
                "docs/auth.md" to "| `visualization.release` | Release a visualization's draft (a test case, the transform pin RELEASED",
                "modules/authorization/src/main/resources/auth-contracts/v1/system-baseline.json" to
                    "      \"restriction\": \"Release a visualization's draft (a test case, the transform pin RELEASED",
                "modules/authorization/src/main/resources/auth-contracts/v1/system-baseline.json" to
                    "      \"restriction\": \"Run a dashboard — the set evaluation and the transform run WITHOUT consulting",
                "docs/versioning.md" to "with at least one test case, its transform pin RELEASED (or the 142 cascade",
                "docs/ui-screens.md" to "the inputs and their columns, the transform pin with its status and bindings",
                "modules/dag/src/main/kotlin/co/datapipelines/executor/RefreshAbortFlags.kt" to " * a pending transform, a source",
                "modules/mcp-server/src/main/resources/skill/dashboards.md" to "(or of the transform's output)",
                "modules/mcp-server/src/main/resources/skill/dashboards-errors.md" to
                    "stage `transform`: `dashboard.runtime.dependency_missing`, `pipeline.script.row_shape_mismatch`",
                "modules/web/src/test/kotlin/co/datapipelines/web/ui/site/SiteHandTypedCountsGuardTest.kt" to
                    "\"d\", \"viewBox\", \"transform\")",
                "docs/ui-screens.md" to "5. **Motion is `transform` on the drawers and `opacity` on the backdrop**",
                "modules/web/src/main/resources/static/js/pipeline-editor/graph.js" to
                    "// whole container carries the pan/zoom transform, so cards scale WITH the canvas",
                "modules/web/src/main/resources/templates/site/compare-dbt.html" to "dbt transforms in place, inside the engine",
                "modules/web/src/main/resources/templates/login.html" to "<b>Transform</b><small>Reusable logic</small>",
            )

        /** The node noun in those same files stays red: the path entries admit the block, not the word. */
        private val NOT_ADMITTED =
            listOf(
                "modules/dependency-contract/src/main/kotlin/co/datapipelines/dependencies/Families.kt" to
                    "val TRANSFORM = FamilyKey(\"transform\")",
                "modules/web/src/main/resources/static/js/dependencies/tree-view.js" to "    TRANSFORM: \"Transform\",",
                "modules/web/src/main/resources/static/js/dependencies/tree-view.js" to "// a transform node's pane",
                "tests/browser-tests/src/test/kotlin/co/datapipelines/browser/DependenciesDashboardBrowserTest.kt" to
                    "        // the board's transform node",
                XSLT_POLICY_PATH to "val transformNode = 1",
                XSLT_POLICY_PATH to "$XSLT_POLICY_LINE // a TRANSFORM node",
                "guard.css" to ".type-transform {",
                "guard.css" to "--type-transform: …",
                "guard.css" to "[data-transform]",
                "guard.css" to ".transform-face {",
                "guard.css" to ".transform-node {",
                "guard.css" to ".type-transform { transform: translateX(0); }",
                "guard.css" to "--type-transform: translateX(0);",
                "guard.css" to "transition: transform-face 120ms ease;",
                "guard.css" to "    transform var(--duration-fast) var(--type-transform);",
                "guard.css" to "/* transform var(--duration-fast) var(--ease-out); */",
                "guard.css" to "will-change: data-transform;",
                "guard.css" to ".transform-origin { color: inherit; }",
                "guard.css" to "transform: var(--type-transform);",
                "guard.css" to "/* transform/opacity only; transform node */",
                "guard.js" to "transform: translateX(0);",
                "docs/mcp-server.md" to "and so is a TRANSFORM node (use templates_evaluate)",
                "modules/mcp-server/src/main/kotlin/co/datapipelines/mcp/VisualizationsTools.kt" to "a pinned TRANSFORM template",
                "docs/auth.md" to "`GET /partials/templates/transform-face`",
                "modules/authorization/src/main/resources/auth-contracts/v1/system-baseline.json" to
                    "      \"id\": \"handler|GET /partials/templates/transform-face\",",
                "docs/versioning.md" to "a transform template's draft",
                "modules/mcp-server/src/main/resources/skill/dashboards.md" to "a pinned transform template that reshapes",
                "docs/ui-screens.md" to "the transform face's Save draft",
                "modules/web/src/main/resources/static/js/pipeline-editor/graph.js" to "the card says `transform` until the pin resolves",
                "modules/web/src/main/resources/templates/site/roadmap.html" to "No JSONata or JavaScript transform nodes yet",
                "modules/web/src/main/resources/templates/login.html" to "<b>Transform</b><small>Node</small>",
            )
    }
}
