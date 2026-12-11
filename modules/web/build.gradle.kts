import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkerExecutor
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// module-structure.md §5.9 — the aggregation layer. Lists every module it touches
// EXPLICITLY (§4.2): it could reach most of them transitively through mcp-server,
// and declaring them is what makes the table checkable.
plugins { id("datapipelines.common-conventions") }

dependencies {
    implementation(project(":modules:typesystem"))
    implementation(project(":modules:calculators"))
    implementation(project(":modules:pipeline-contract"))
    implementation(project(":modules:templates"))
    // 7b: the script-evaluation pool and the §8.1 test-runner bean (transform-nodes §4.3/§8.1).
    implementation(project(":modules:scripting"))
    implementation(project(":modules:datasources"))
    implementation(project(":modules:staging"))
    implementation(project(":modules:dag"))
    implementation(project(":modules:auth"))
    implementation(project(":modules:application"))
    implementation(project(":modules:mcp-server"))
    // #194 lane D: the parameter-set REST surface and the engine's wiring (record §2.4 — the
    // edge was allowed ahead; now that `web` compiles against the engine it is declared).
    implementation(project(":modules:parameters"))
    // #9: the schedules REST surface, the pipeline executor adapter and the scheduler's ports'
    // implementations (web/config is the composition root — scheduler design revision §6.2, A3).
    implementation(project(":modules:scheduler"))
    // #266: the execution-event record's and the replay log's batching writers, their recorder and
    // their metrics (module-structure §5.19).
    implementation(project(":modules:persistence"))
    // #10 L1b: the visualization/dashboard REST routes and the module's wiring (web/config/VisualizationConfiguration)
    // — the edge the root map allowed ahead, declared now that `web` compiles against it.
    implementation(project(":modules:visualization"))
    // #785 — the managed lake: LakeCatalogStartupCheck calls its after-Flyway boot check (web/config).
    implementation(project(":modules:lake"))
    // #868 G1 — the release wiring: the production FamilyRegistry, GraphLimits and the ReleasePlanningDeadline seam
    // (web/release/ReleaseConfiguration) are dependency-contract types.
    implementation(project(":modules:dependency-contract"))
    // #987 (js-rendered F3, brief D2): ui/JsRenderedAssetConfig serves the chart engine's files to the page from the
    // engine module's resources, in the order JsRenderedEngineFiles gives — the same files the server draws with.
    implementation(project(":modules:js-rendered"))

    implementation(libs.spring.boot.starter.web)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.starter.thymeleaf)
    implementation(libs.spring.boot.starter.validation)
    // spring-jdbc: EngineConfiguration/DomainConfiguration declare the dag/datasources/
    // pipeline-contract repositories as @Bean methods (015), so NamedParameterJdbcTemplate
    // is a COMPILE-time type here, not merely a runtime one.
    implementation(libs.spring.boot.starter.jdbc)
    // Redis: post-completion SSE event log (1h) + per-user rate-limit counters.
    // The durable 7-day record is dag's ExecutionEventRepository (D9).
    implementation(libs.spring.boot.starter.data.redis)
    implementation(libs.micrometer.core)
    implementation(libs.jackson.module.kotlin)
    // 033: renders the packaged spec set (classpath:docs/*.md) at /docs. Extension
    // selection justified at the version pin in libs.versions.toml.
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)

    // DEVIATION from §5.9's external-dep list, following the precedent `auth` and
    // `mcp-server` set, and reported to the orchestrator. All three are existing catalog
    // aliases — no new artifact enters the build:
    //  - oauth2-client: web reads the principal `auth`'s filters put in
    //    `SecurityContextHolder` and registers its own servlet filters ahead of the
    //    Spring Security chain, so `spring-security-core`/`-web` are COMPILE-time types
    //    here, not merely runtime ones. `auth` declares this starter `implementation`,
    //    which puts it on web's runtime classpath but not its compile classpath.
    //  - coroutines: `PipelineExecutor.execute` and `EventEmitter.emit` are `suspend`;
    //    the SSE surface drives them from a servlet thread.
    //  - slf4j: request/SSE diagnostics (observability §3.4 — every module logs via the API).
    implementation(libs.spring.boot.starter.oauth2.client)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.slf4j.api)

    // --- Tests -------------------------------------------------------------------
    // #756 — the shared snapshot log capture (module-structure §5.23); test-only, testImplementation alone.
    testImplementation(project(":modules:log-capture"))
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.kotlinx.coroutines.test)
    // Module-local integration tests: a Postgres container running app's real V1
    // migration (executions + execution_events) and a Redis container for the SSE event
    // log, the result cursor and the rate-limit counters. Same aliases `dag` and `auth`
    // already use; `testcontainers` (core) is the GenericContainer Redis rides on.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.postgresql)
    // Real forward-only cursors for the result-store round trip (the fixture dag's own
    // RedisResultStoreIntegrationTest uses); the alias already exists in the catalog.
    testImplementation(libs.h2)
    // The integration test drives dag's repository classes against a Postgres container
    // directly (spring-jdbc is a main dependency — see above).
    // Konsist architecture guard for the web layer (module-structure.md §7.8).
    testImplementation(libs.konsist)
    // jsoup: the script-block XSS render test (185) parses the rendered editor page to
    // decide whether the JSON blobs stayed inside their script elements — a parse-level
    // question a regex over the raw output cannot answer (a script element's content is
    // raw text, so string content and injected markup are indistinguishable without a
    // parser). Test scope only; version pinned in libs.versions.toml.
    testImplementation(libs.jsoup)
}

// Owner-authored starter and dashboard runtime are own code, not third-party assets.
val generateVendoredAssetNotices = tasks.register<VendoredAssetNoticesTask>("generateVendoredAssetNotices") {
    manifest.set(layout.projectDirectory.file("src/main/resources/static/vendor/design-system/vendor-manifest.json"))
    vendorDirectory.set(layout.projectDirectory.dir("src/main/resources/static/vendor"))
    firstParty.set(listOf("design-system", "datapipelines-dashboard-runtime"))
    outputDirectory.set(layout.buildDirectory.dir("generated/vendored-asset-notices"))
}

// 033 — the spec set ships IN THE JAR: docs served in-product always describe the version
// they run on (the round's structural argument). 096 §G (review finding F4) INVERTED the
// selection: it was `include("*.md")` minus five excludes, which is a DENYLIST — a new
// `docs/*.md` was published to the world the moment it landed, and the only thing standing
// between a contributor note and the public site was somebody remembering to add an exclude.
// That is the exact inversion `rules/04-configuration.md`'s PUBLIC_ENDPOINTS principle
// forbids (and auth.md §8.3 now applies to routes): the default is private, the exceptions
// are enumerated, and each one is a decision somebody took. The list below IS that decision
// record — a new doc is private until its filename is added here, which is a visible diff on
// a line whose whole job is to be read.
//
// The exclusion is also what makes link rewriting mandatory (033 §A): packaged docs link to
// non-packaged targets, and those links must not ship dead. DocsRenderer rewrites them to
// canonical GitHub URLs; DocsRenderingTest asserts every relative link resolves one way or
// the other. DocsCatalog still fails fast at startup on a packaged doc with no index group,
// so adding a filename here without grouping it is a boot failure, not a silent publish.
// scripts/docs-audit.sh keeps guarding the source set — this copies, never edits.
//
// NOT packaged, and why: semantic-layer-research.md, SPEC-REVIEW-2026-08.md,
// ARCH-AUDIT-2026-08.md and TEST-GAP-2026-09.md are contributor material (research notes,
// review records, findings pending review) — an operator running this deployment is not the
// audience, and shipping "pending review" findings in the product jar would read as product
// documentation. template-hierarchy-design.md proposes schema and contract that does not
// exist yet, so shipping it would describe a version nobody runs.
tasks.named<ProcessResources>("processResources") {
    from(generateVendoredAssetNotices) { into("static/vendor") }
    from(rootProject.layout.projectDirectory.dir("docs")) {
        into("docs")
        include(
            "auth.md",
            "calculators.md",
            "configuration.md",
            "dag-executor.md",
            // #1120 — the relay contract a host builds from, in any language: the dashboard
            // document's companion, public like it (it holds no secret and names no deployment).
            "dashboard-relay.md",
            // #10 L1a — the two dashboard documents and their lifecycle (the implementation spec §15).
            "dashboards.md",
            "datasources.md",
            "deployment.md",
            "enums.md",
            "environments.md",
            "key-providers.md",
            "mcp-server.md",
            "metadata-db.md",
            "module-structure.md",
            "observability.md",
            "pipeline-contract.md",
            "pipeline-editor.md",
            "README.md",
            "rest-api.md",
            "ROADMAP.md",
            // #699 — the scheduler's operating contract, under the Operations manual.
            "scheduler.md",
            "staging.md",
            "templates.md",
            "type-system.md",
            "ui-screens.md",
            "versioning.md",
        )
    }
}

// 027b A/B/C+D — automated coverage for the pipeline-editor JS (the SSE frame
// parser, the execute-path wire coercion, the result-panel paging). No JS test
// harness existed in the repo and 027's six execute-path fixes shipped with
// zero automated coverage; these run on Node's BUILT-IN test runner
// (`node --test`), so they add NO package, NO lockfile, NO runner dependency —
// the deliberate dependency decision, named in the 027b handback. Node >= 18
// (the runner's floor); the editor JS is browser IIFE code published on
// `window`, which the tests shim and require directly.
//
// Node-less machines SKIP with a lifecycle banner rather than fail the build:
// the Gradle toolchain pins JDK, not node, and every other module builds
// node-free. Where node exists (dev boxes, this guard's audience), a red
// parser/paging test fails `check` like any other test.
val editorJsTests =
    fileTree("src/test/js") {
        include("*.test.mjs")
    }

// #508 — one node --test process per file, each bounded and captured. The old single run over
// all files failed in two ways. With --test-force-exit the parent's forced exit dropped tests
// whose stdout was still queued: shell.test.mjs reported 20-45 of its 54 defined tests across
// the issue's five runs (re-measured 2026-10-11: 45/32/54/54/32), exit 0 every time — silently
// green. And when the run wedged instead, the INHERITed stdout went to the Gradle daemon's
// /dev/null, so no log carried WHICH file stalled (68 of 76 files "Interrupted", twice to the
// 10-minute bound). Now: per file, `node --test --test-reporter=tap <file>` — no force-exit;
// its reason died with the dashboard-proxy teardown fix 15bdbb90, re-verified 2026-10-11
// (exits on its own, 3/3). stdout+stderr captured to build/editor-js-test/<file>.tap, one
// lifecycle line per file into the build log, a per-file kill bound, and a static floor of
// `test(` registrations per file, so ANY short count — a dropped pipe, a crashed child, a
// re-added flag — is red naming the file, never a green that counted less.
/** Queues JS work so Gradle can schedule independent JUnit tasks in the web project. */
abstract class EditorJsTask : DefaultTask() {
    @get:Inject abstract val workerExecutor: WorkerExecutor
}

interface EditorJsParameters : WorkParameters {
    val resetTapDirectory: Property<Boolean>
    val files: ConfigurableFileCollection
    val nodePath: Property<String>
    val tapDirectory: DirectoryProperty
    val fileWorkers: Property<Int>
    val taskMinutes: Property<Long>
    val fileSeconds: Property<Long>
}

abstract class EditorJsWork : WorkAction<EditorJsParameters> {
    private val logger = Logging.getLogger(EditorJsWork::class.java)

    override fun execute() {
        // #1178 — each suite's whole-task bound starts when THIS work starts. The relay suite
        // and the remaining files once shared one deadline, written by the relay at its start:
        // the relay's ~9 min plus the wait for a worker slot spent the other suite's time
        // (gate 9d58e05a7, cycle 3: 4 files killed, 75 not run). Neither can spend the other's now.
        val deadlineNanos = System.nanoTime() + TimeUnit.MINUTES.toNanos(parameters.taskMinutes.get())
        val node = File(parameters.nodePath.get())
        val testFiles = parameters.files.files.sortedBy { it.name }
        if (testFiles.isEmpty()) throw GradleException("editorJsTest found no *.test.mjs under src/test/js — the guard ran vacuously")
        val version = nodeVersion(node)
        logger.lifecycle("editorJsTest: {} on {}", node.absolutePath, version)

        // Wipe first: accumulating would let a PREVIOUS run's TAP files read as this run's
        // trace (the same rule websiteExportAssets applies to its export directory).
        val tapDir = parameters.tapDirectory.get().asFile
        if (parameters.resetTapDirectory.get()) tapDir.deleteRecursively()
        tapDir.mkdirs()

        val workers = minOf(parameters.fileWorkers.get(), testFiles.size)
        val fileBoundMs = TimeUnit.SECONDS.toMillis(parameters.fileSeconds.get())

        // Start larger files early in a concurrent run. Reporting always follows filename order.
        val queue = if (workers == 1) testFiles else testFiles.sortedByDescending { it.length() }
        logger.lifecycle("editorJsTest: {} file worker(s) for {} files", workers, queue.size)
        val pool = Executors.newFixedThreadPool(workers)
        val results =
            try {
                val pending = queue.associateWith { file -> pool.submit<EditorJsFileResult> { runFile(node, file, tapDir, deadlineNanos, fileBoundMs) } }
                testFiles.map { pending.getValue(it).get() }
            } finally {
                pool.shutdownNow()
            }

        val allResults = if (parameters.resetTapDirectory.get()) {
            results
        } else {
            val relayName = "dashboard-relay-check.test.mjs"
            listOf(readTap(relayName, 1, 0, File(tapDir, "$relayName.tap"))) + results
        }
        report(allResults)
    }

    private fun runFile(node: File, file: File, tapDir: File, deadlineNanos: Long, fileBoundMs: Long): EditorJsFileResult {
        if (System.nanoTime() >= deadlineNanos) return EditorJsFileResult(file.name, floor = 0, notRun = true)
        // The static floor: every `test(` call site in the file must be REPORTED by the
        // run. Files registering inside a loop report MORE than the floor, so it is a
        // lower bound, never an equality — but any count under it means defined tests
        // were never counted, whatever dropped them.
        val floor = Regex("^\\s*test\\(", RegexOption.MULTILINE).findAll(file.readText()).count()
        val tapFile = File(tapDir, file.name + ".tap")
        val proc =
            ProcessBuilder(node.absolutePath, "--test", "--test-reporter=tap", file.absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(tapFile))
                .start()
        try {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(0L)
            val waitMs = minOf(fileBoundMs, remainingMs)
            if (!proc.waitFor(waitMs, TimeUnit.MILLISECONDS)) {
                return EditorJsFileResult(file.name, floor, hungAfterSeconds = TimeUnit.MILLISECONDS.toSeconds(waitMs))
            }
            return readTap(file.name, floor, proc.exitValue(), tapFile)
        } finally {
            if (proc.isAlive) {
                proc.descendants().forEach { it.destroyForcibly() }
                proc.destroyForcibly()
            }
        }
    }

    private fun readTap(name: String, floor: Int, exit: Int, file: File): EditorJsFileResult {
        val tap = file.readText()
        return EditorJsFileResult(
            name, floor, exit = exit, tests = tapCount(tap, "tests"), pass = tapCount(tap, "pass"),
            fail = tapCount(tap, "fail"), cancelled = tapCount(tap, "cancelled"),
        )
    }

    private fun report(results: List<EditorJsFileResult>) {
        // The trace the swallowed INHERIT never let into a log: one line per file, then the
        // total, in the BUILD LOG where the gate's grep and the human both read.
        for (result in results) logger.lifecycle("editorJsTest: {}", result.line())
        logger.lifecycle(
            "editorJsTest: total: tests {} pass {} fail {} cancelled {} across {} file(s), {} hung, {} not run",
            results.sumOf { it.tests ?: 0 },
            results.sumOf { it.pass ?: 0 },
            results.sumOf { it.fail ?: 0 },
            results.sumOf { it.cancelled ?: 0 },
            results.size,
            results.count { it.hungAfterSeconds != null },
            results.count { it.notRun },
        )
        val offenders = results.mapNotNull { it.offence() }
        if (offenders.isNotEmpty()) {
            throw GradleException(
                "editorJsTest FAILED — ${offenders.size} of ${results.size} file(s) offended (per-file TAP under " +
                    "build/editor-js-test/):\n  " + offenders.joinToString("\n  "),
            )
        }
    }

    /** One test file's outcome; the counts are null when the file left them unknown (hung, no summary). */
    private data class EditorJsFileResult(
        val file: String,
        val floor: Int,
        val exit: Int? = null,
        val tests: Int? = null,
        val pass: Int? = null,
        val fail: Int? = null,
        val cancelled: Int? = null,
        val hungAfterSeconds: Long? = null,
        val notRun: Boolean = false,
    )

    /** The per-file lifecycle line for the build log: counts, plus which bound fired when one did. */
    private fun EditorJsFileResult.line(): String {
        val counts = "tests ${tests ?: "?"} pass ${pass ?: "?"} fail ${fail ?: "?"} cancelled ${cancelled ?: "?"}"
        return when {
            notRun -> "$file: NOT RUN — the whole-task bound expired"
            hungAfterSeconds != null -> "$file: $counts — HUNG after $hungAfterSeconds s, killed"
            else -> "$file: $counts"
        }
    }

    /** Why this file fails the task, most specific reason first; null when it ran clean and complete. */
    private fun EditorJsFileResult.offence(): String? =
        when {
            notRun -> "$file NOT RUN — the ${parameters.taskMinutes.get()}-minute whole-task bound expired"
            hungAfterSeconds != null ->
                "$file HUNG after $hungAfterSeconds s (per-file bound ${parameters.fileSeconds.get()} s) — killed"
            (fail ?: 0) > 0 -> "$file reported $fail failing test(s)"
            (cancelled ?: 0) > 0 -> "$file reported $cancelled cancelled test(s)"
            tests == null -> "$file exited $exit but wrote no TAP summary — its counts cannot be verified"
            tests < floor -> "$file reported $tests tests, below the static floor of $floor test( registrations"
            (exit ?: 1) != 0 -> "$file exited $exit with every reported test passing"
            else -> null
        }

    /** The LAST top-level TAP summary line for a label; node indents subtest summaries, this anchors at 0. */
    private fun tapCount(tap: String, label: String): Int? =
        Regex("^# $label (\\d+)$", RegexOption.MULTILINE).findAll(tap).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    private fun nodeVersion(node: File): String =
        ProcessBuilder(node.absolutePath, "--version")
            .start()
            .inputStream
            .bufferedReader()
            .readText()
            .trim()
}

fun registerEditorJsSuite(name: String, suiteFiles: FileTree, resetTapDirectory: Boolean) = tasks.register<EditorJsTask>(name) {
    group = "verification"
    description = "Runs the pipeline-editor JS unit tests (sse parser, coercion, paging) on node --test, one process per file."
    doLast {
        val node =
            System.getenv("PATH")
                ?.split(File.pathSeparator)
                ?.asSequence()
                ?.map { File(it, "node") }
                ?.firstOrNull { it.canExecute() }
        if (node == null) {
            logger.lifecycle("editorJsTest SKIPPED — node not on PATH (install Node >= 18 to run the editor JS guard)")
            return@doLast
        }
        val fileWorkers = providers.gradleProperty("dp.test.js.forks").orNull?.toInt() ?: 1
        require(fileWorkers > 0) { "dp.test.js.forks must be positive" }
        val limit = minOf(fileWorkers, gradle.startParameter.maxWorkerCount)
        val tapOutput = layout.buildDirectory.dir("editor-js-test")
        workerExecutor.noIsolation().submit(EditorJsWork::class) {
            files.from(suiteFiles)
            this.resetTapDirectory.set(resetTapDirectory)
            nodePath.set(node.absolutePath)
            tapDirectory.set(tapOutput)
            this.fileWorkers.set(limit)
            taskMinutes.set(EDITOR_JS_TEST_BOUND_MINUTES)
            fileSeconds.set(EDITOR_JS_FILE_BOUND_SECONDS)
        }
        if (limit == 1 || name == "fixedPortRelayJsTest") workerExecutor.await()
    }
}

// The relay fixture has its own timed process pool. Give it the first test slot, then
// let ordinary JS files, JUnit and the focused suites run together. The normal entry
// point still owns every file and publishes all TAP reports in their original directory.
val relayFileName = "dashboard-relay-check.test.mjs"
val isolateRelay = file("src/test/js/$relayFileName").isFile &&
    (providers.gradleProperty("dp.test.js.forks").orNull?.toInt() ?: 1) > 1
if (isolateRelay) {
    val relay = registerEditorJsSuite("fixedPortRelayJsTest", editorJsTests.matching { include(relayFileName) }, true)
    registerEditorJsSuite("editorJsTest", editorJsTests.matching { exclude(relayFileName) }, false).configure {
        dependsOn(relay)
    }
    rootProject.allprojects {
        tasks.withType<Test>().configureEach { mustRunAfter(relay) }
    }
    // #1178 — the relay's rounds run on real timers. They lost 3, then 2, of their 52 cases only in
    // gate cycles where the js-rendered suite (`node --test` over 50 files, by default one process
    // fewer than the host's CPUs at once, not the slice's quota) ran beside them, and 1 of 52 again when
    // that suite and the compile ran beside them on purpose; with the compile alone, 52/52. The
    // suite now waits for the relay like the JUnit tasks above (about 9.5 min, the relay's run).
    project(":modules:js-rendered").tasks.named { it == "jsRenderedTest" }.configureEach { mustRunAfter(relay) }
} else {
    registerEditorJsSuite("editorJsTest", editorJsTests, true)
}

/**
 * How long editorJsTest waits for ONE file's node --test before killing its tree: the slowest
 * file measured 6.9 s serially (toast.test.mjs, node v24.21.0, 2026-10-11; it sleeps by design),
 * x10 is ~70 s, rounded up to 90 s for gate-load headroom. A kill is a red verdict NAMING the
 * file — the bounded, self-naming shape #508 asked for.
 *
 * Raised to 240 s (#1121): dashboard-relay-check.test.mjs drives real relays with real timers
 * (107 s warm standalone, 2026-11-27) — the 90 s fence killed it red before it could finish.
 * The bound stays the LAST-resort hang fence it was, sized to that file plus gate-load margin;
 * nothing bounds an individual test in this invocation, so this file bound is the whole fence.
 *
 * Raised to 600 s (#1121 round 5): the r4 review's C2 correction completed the checker matrix
 * (every mandatory subcheck x outcome x human/JSON — 620 rounds through real relays), and the
 * same file now measures 415 s warm standalone (2026-11-27, 11/11 green); 240 s killed it red
 * before it could finish. 600 s is 415 s with ~1.45x gate-load headroom. The whole-task bound
 * below rose to 15 min in the same step: the task measured 594 s warm (all 100 files, 1317/1317,
 * BUILD SUCCESSFUL), and a dashboard file that legitimately runs to the 600 s fence plus the
 * other files' ~180 s must still leave every file its turn — 900 s covers that worst
 * legitimate case (780 s) with ~15% margin.
 *
 * Raised to 810 s (#1230): the 415 s above was stale. Seven kept workstation gate results,
 * 2026-12-08 to 2026-12-10, measured the file at 557.4, 557.9, 557.9, 558.1, 558.1, 558.6 and
 * 558.6 s, so 600 s left it 1.07x; 558.6 s with the same 1.45x headroom is 810 s. On CI the file
 * runs beside the js-rendered suite: it passed under the 600 s fence in the gate build of run
 * 48279815646 and was killed at it in runs 48386784276 and 48645850391. The whole-task bound below
 * rose to 20 min by its own rule: 810 s plus the 211 s the other files took in run 48386784276's
 * gate build is 1021 s, and ~15% margin makes it 1174 s. Both stay last-resort hang fences.
 */
val EDITOR_JS_FILE_BOUND_SECONDS = 810L

/**
 * How long ONE editor JS task runs, from its own start, before every remaining file is reported
 * NOT RUN. Under dp.test.js.forks > 1 fixedPortRelayJsTest and editorJsTest each get the whole
 * bound (#1178); a hung or unrun file in either still fails the build.
 */
val EDITOR_JS_TEST_BOUND_MINUTES = 20L

tasks.named("check") {
    dependsOn("editorJsTest")
}

// 033 Decision 3 — S3 cold fallback for the marketing site. `websiteExport` renders the
// public site through the SAME templates AND the same controllers the app serves, and copies
// the assets those pages reference, into build/website-export/ — ready for an emergency
// `aws s3 sync` (procedure in docs/deployment.md). The renderer lives in the test source set
// (SiteExportMain, delegating to SitePageRenderer) because the offline Thymeleaf render needs
// spring-test's mock web context; drop this block if the fallback rots unused.
//
// 073 widened it from one page to the whole public surface: the homepage, every intent-cluster
// page, the public docs index and every packaged doc, each written as <path>/index.html, plus
// robots.txt and a sitemap.xml. The exported sitemap carries no lastmod — the build timestamp
// comes from a Spring bean this process does not have, and an invented date is worse than an
// absent optional field.
val websiteExportAssets =
    tasks.register<Copy>("websiteExportAssets") {
        group = "distribution"
        description = "Copies the marketing site's assets into build/website-export (033 fallback)."
        // Wipe first. A Copy adds; it never removes, so an export directory left over from a
        // previous run makes the whole export un-reproducible — and, worse, makes the
        // completeness check in SiteExportMain pass on a file THIS run did not produce
        // (measured, 2026-09-04: removing the css copy still exported "successfully").
        val exportDir = layout.buildDirectory.dir("website-export")
        doFirst { exportDir.get().asFile.deleteRecursively() }
        from("src/main/resources/static/site") { into("site") }
        from("src/main/resources/static/vendor/design-system") { into("vendor/design-system") }
        from(generateVendoredAssetNotices) { into("vendor") }
        // Site v2: site.css declares its own faces (Manrope, JetBrains Mono) by relative url();
        // the export's completeness check reads href/src, not CSS url(), so this copy is the
        // only thing standing between the static site and system-font fallback.
        from("src/main/resources/static/vendor/fonts") { into("vendor/fonts") }
        // 073: the public docs pages reference /css/docs.css through the layout's extraCss
        // slot. Without this the exported doc pages render as unstyled full-width prose —
        // which is exactly what the first export produced, and what a 404 on a stylesheet
        // looks like when nothing checks for it.
        from("src/main/resources/static/css") { into("css") }
        from("src/main/resources/static/favicon.ico")
        into(layout.buildDirectory.dir("website-export"))
    }

tasks.register<JavaExec>("websiteExport") {
    group = "distribution"
    description = "Renders the public site (pages, docs, robots, sitemap) + assets under build/website-export (033 fallback)."
    dependsOn("testClasses", websiteExportAssets)
    mainClass.set("co.datapipelines.web.ui.SiteExportMainKt")
    classpath = sourceSets["test"].runtimeClasspath
    // Resolved in doFirst: a Provider passed through vararg `args` stringifies instead of unwrapping.
    val outDir = layout.buildDirectory.dir("website-export")
    doFirst { args(outDir.get().asFile.absolutePath) }
}

// #1023 D4 — the font ledger's guard re-runs when only git history changes. Every test task takes the
// repository's FILES as an input, never git's own directory (RepoTestInputs.EXCLUDES), so a commit that edits or
// deletes a landed ledger line and a second commit that puts the working tree back would leave this task
// UP-TO-DATE and report FontPathLedgerTest's old green over a history it refuses. This input is the ledger's
// history itself: the commits of HEAD's history that changed it, in order, and whether the checkout is shallow.
// A ValueSource (the exemplar is buildSrc's ExistingRepoPaths): obtained only when this task's inputs are
// fingerprinted, so a build that does not run module web's tests runs no git; a git failure becomes the value
// and the test reports it, never the build's configuration.
abstract class FontLedgerHistory : ValueSource<String, FontLedgerHistory.Parameters> {
    interface Parameters : ValueSourceParameters {
        val root: DirectoryProperty
        val ledger: Property<String>
    }

    @get:javax.inject.Inject
    abstract val execOperations: org.gradle.process.ExecOperations

    override fun obtain(): String =
        listOf(
            listOf("rev-parse", "--is-shallow-repository"),
            listOf("rev-list", "--full-history", "HEAD", "--", parameters.ledger.get()),
        ).joinToString("\n") { args -> "git ${args.joinToString(" ")} → ${git(args)}" }

    private fun git(args: List<String>): String {
        val out = ByteArrayOutputStream()
        return try {
            val result =
                execOperations.exec {
                    workingDir = parameters.root.get().asFile
                    commandLine(listOf("git") + args)
                    isIgnoreExitValue = true
                    standardOutput = out
                    errorOutput = out
                }
            "exit ${result.exitValue}\n$out"
        } catch (e: GradleException) {
            "could not run git: ${e.message}"
        }
    }
}

tasks.named<Test>("test") {
    // #1058: the single-fork suite (the lane check's -Pdp.test.forks=1) keeps about 270 MB of Konsist PSI plus the
    // packaged-docs fixtures live and ended at the conventions' 1 GiB ceiling, so it died with "Java heap space" at
    // whichever test allocated next. The web suite defaults to 1536m for Gate A and CI. A command-line
    // -Pdp.test.heap (2g in the lane check) takes precedence over that web-specific default.
    maxHeapSize = gradle.startParameter.projectProperties["dp.test.heap"] ?: "1536m"
    inputs.property(
        "fontLedgerHistory",
        providers.of(FontLedgerHistory::class.java) {
            parameters.root.set(rootProject.layout.projectDirectory)
            parameters.ledger.set("modules/web/src/test/resources/fonts/font-path-ledger.txt")
        },
    )
}
