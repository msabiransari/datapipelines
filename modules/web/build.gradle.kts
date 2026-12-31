import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.work.DisableCachingByDefault
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkerExecutor
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.time.Duration
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
    // #1347 — the Pages asset contract (web/ui/pages/PackagedHtmxRuntime implements HtmxRuntimeProvider over the one
    // static/vendor/htmx file) and the two refusing authority beans (web/config/PagesAuthorityConfiguration).
    implementation(project(":modules:pages"))

    implementation(libs.spring.boot.starter.webmvc)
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
    // #834: Boot 4 auto-configures Jackson 3 by default. spring-boot-jackson2 keeps the Boot-managed Jackson 2
    // ObjectMapper (RequestBodyCapFilter's customizer, the admin CLI's context, the MCP transport) and
    // `spring.http.converters.preferred-json-mapper=jackson2` makes it the MVC converter's mapper, until the
    // Jackson 3 migration removes the compatibility wiring.
    implementation(libs.spring.boot.jackson2)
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
    implementation(libs.spring.boot.starter.security.oauth2.client)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.slf4j.api)

    // --- Tests -------------------------------------------------------------------
    // #756 — the shared snapshot log capture (module-structure §5.23); test-only, testImplementation alone.
    testImplementation(project(":modules:log-capture"))
    // #1290 — test-only rank-7 promotion extension fixture (module-structure §5.27); testImplementation alone.
    testImplementation(project(":modules:promotion-test-family"))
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
    // jsoup, Web's own use: the script-block XSS render test (185) parses the rendered editor
    // page to decide whether the JSON blobs stayed inside their script elements — a parse-level
    // question a regex over the raw output cannot answer (a script element's content is raw
    // text, so string content and injected markup are indistinguishable without a parser).
    // Test scope here; Web's runtime receives the components module's production parser
    // through `:modules:pages` (#1347). Version pinned in libs.versions.toml.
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
// the deliberate dependency decision, named in the 027b handback. Node 18.17+
// or >= 20.0.0 (the runner floor for `--test-reporter=tap`, full `# suites`
// TAP summaries, and nested `describe()` support); the editor JS is browser IIFE code published on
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
@DisableCachingByDefault(because = "Node test verdicts stay out of the Gradle build cache like JVM Test tasks")
abstract class EditorJsTask : DefaultTask() {
    @get:Inject abstract val workerExecutor: WorkerExecutor

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val testFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val extraInputs: ConfigurableFileCollection

    @get:Input
    abstract val inputFingerprint: Property<String>

    @get:Optional
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val relayResultDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val tapDirectory: DirectoryProperty
}

interface EditorJsParameters : WorkParameters {
    val files: ConfigurableFileCollection
    val nodePath: Property<String>
    val nodeVersionText: Property<String>
    val tapDirectory: DirectoryProperty
    val tapDisplayPath: Property<String>
    val relayResultDirectory: DirectoryProperty
    val requireRelayFile: Property<Boolean>
    val writeRelaySummary: Property<Boolean>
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
        val testFiles = validateSuiteInputs()
        logger.lifecycle("editorJsTest: {} on {}", node.absolutePath, parameters.nodeVersionText.get())

        // Wipe first: accumulating would let a PREVIOUS run's TAP files or summary read as this
        // run's trace (the same rule websiteExportAssets applies to its export directory).
        val tapDir = parameters.tapDirectory.get().asFile
        withOutputOwnership(tapDir) {
            resetTapDirectory(tapDir)
            runAndPublish(node, testFiles, tapDir, deadlineNanos)
        }
    }

    private fun runAndPublish(
        node: File,
        testFiles: List<File>,
        tapDir: File,
        deadlineNanos: Long,
    ) {
        val results = runSuiteFiles(node, testFiles, tapDir, deadlineNanos)
        val allResults =
            if (parameters.relayResultDirectory.isPresent) {
                listOf(importValidatedRelayResult(parameters.relayResultDirectory.get().asFile, tapDir)) + results
            } else {
                results
            }
        report(allResults, tapDir, parameters.tapDisplayPath.get())
        if (parameters.writeRelaySummary.get()) {
            val relayResult =
                results.singleOrNull { it.file == RELAY_FILE_NAME }
                    ?: throw GradleException("fixedPortRelayJsTest did not produce a result for $RELAY_FILE_NAME")
            writeRelaySummary(tapDir, relayResult)
        }
    }

    private fun validateSuiteInputs(): List<File> {
        val testFiles = parameters.files.files.sortedBy { it.name }
        val version = parameters.nodeVersionText.get()
        val problem =
            when {
                testFiles.isEmpty() -> {
                    "editorJsTest found no *.test.mjs under src/test/js — the guard ran vacuously"
                }

                parameters.requireRelayFile.get() && testFiles.none { it.name == RELAY_FILE_NAME } -> {
                    "editorJsTest FAILED — required relay suite $RELAY_FILE_NAME is missing from src/test/js"
                }

                version.startsWith("PROBE_FAILED:") -> {
                    "editorJsTest FAILED — could not determine Node version: ${version.removePrefix("PROBE_FAILED:")}"
                }

                !isSupportedNodeVersion(version) -> {
                    "editorJsTest FAILED — requires Node 18.17+ or >= 20.0.0 (found '$version'; " +
                        "--test-reporter=tap with full TAP summary and nested describe() support)"
                }

                else -> {
                    null
                }
            }
        if (problem != null) throw GradleException(problem)
        return testFiles
    }

    @Suppress("TooGenericExceptionCaught") // preserve primary worker failure while ensuring pool drain
    private fun runSuiteFiles(
        node: File,
        testFiles: List<File>,
        tapDir: File,
        deadlineNanos: Long,
    ): List<EditorJsFileResult> {
        val workers = minOf(parameters.fileWorkers.get(), testFiles.size)
        val fileBoundMs = TimeUnit.SECONDS.toMillis(parameters.fileSeconds.get())
        // Start larger files early in a concurrent run. Reporting always follows filename order.
        val queue = if (workers == 1) testFiles else testFiles.sortedByDescending { it.length() }
        logger.lifecycle("editorJsTest: {} file worker(s) for {} files", workers, queue.size)
        val pool = Executors.newFixedThreadPool(workers)
        var primaryError: Throwable? = null
        var drainError: Throwable? = null
        var results: List<EditorJsFileResult> = emptyList()
        try {
            val completed = ExecutorCompletionService<EditorJsFileResult>(pool)
            val stopped = AtomicBoolean(false)
            val files = queue.iterator()

            fun submitNext() {
                if (stopped.get() || !files.hasNext()) return
                val file = files.next()
                completed.submit {
                    try {
                        runFile(node, file, tapDir, deadlineNanos, fileBoundMs)
                    } catch (failure: Throwable) {
                        stopped.set(true)
                        throw failure
                    }
                }
            }
            repeat(workers) { submitNext() }
            results = List(queue.size) { completed.take().get().also { submitNext() } }.sortedBy { it.file }
        } catch (t: Throwable) {
            primaryError = t
        } finally {
            pool.shutdownNow()
            if (!awaitPoolTerminationUninterruptibly(pool, POOL_DRAIN_SECONDS)) {
                drainError = GradleException("editorJsTest: worker pool did not drain within ${POOL_DRAIN_SECONDS}s")
            }
        }
        rethrowWithSecondary(primaryError, drainError)
        return results
    }

    private fun awaitPoolTerminationUninterruptibly(
        pool: java.util.concurrent.ExecutorService,
        seconds: Long,
    ): Boolean {
        val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        var drainInterrupted = false
        var terminated = pool.isTerminated
        while (!terminated) {
            val remaining = drainDeadline - System.nanoTime()
            if (remaining <= 0L) break
            try {
                terminated = pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                drainInterrupted = true
            }
        }
        if (drainInterrupted) Thread.currentThread().interrupt()
        return terminated
    }

    private fun rethrowWithSecondary(
        primary: Throwable?,
        secondary: Throwable?,
    ) {
        if (primary != null) {
            if (secondary != null) primary.addSuppressed(secondary)
            throw primary
        }
        if (secondary != null) throw secondary
    }

    private fun runFile(
        node: File,
        file: File,
        tapDir: File,
        deadlineNanos: Long,
        fileBoundMs: Long,
    ): EditorJsFileResult {
        val started = System.nanoTime()
        if (started >= deadlineNanos) return EditorJsFileResult(file.name, floor = 0, notRun = true)
        val floor = staticFloorFor(file)
        val requiredLeafNames = requiredLeafNamesFor(file.name)
        val tap = File(tapDir, file.name + ".tap")
        val owners = File(tapDir.parentFile, OWNER_DIRECTORY)
        val boundNanos = minOf(deadlineNanos - started, TimeUnit.MILLISECONDS.toNanos(fileBoundMs))
        return try {
            OwnedProcessRun(deadlineNanos = started + boundNanos).withRecord(File(owners, "${file.name}.owner").toPath()) { session ->
                val exit =
                    session.run(
                        listOf(node.absolutePath, "--test", "--test-reporter=tap", file.absolutePath),
                        Path.of("").toAbsolutePath(),
                        tap.toPath(),
                        Duration.ofNanos(boundNanos),
                    )
                readTap(file.name, floor, exit, tap.readText(), requiredLeafNames)
            }
        } catch (timeout: OwnedProcessRun.TimedOut) {
            if (timeout.suppressed.isNotEmpty()) throw GradleException("editorJsTest: cleanup failed after ${file.name} timed out", timeout)
            EditorJsFileResult(file.name, floor, hungAfterSeconds = TimeUnit.NANOSECONDS.toSeconds(boundNanos))
        }
    }

    private fun staticFloorFor(file: File): Int {
        val text = file.readText()
        if (file.name == RELAY_FILE_NAME) {
            val pinnedCount = requiredLeafNamesFor(RELAY_FILE_NAME).size
            val base = Regex("^\\s*(?:test|slotGuard)\\(", RegexOption.MULTILINE).findAll(text).count()
            val full =
                if (System.getenv("RELAY_CHECK_PROFILE") == "full") {
                    Regex("^\\s*full\\(", RegexOption.MULTILINE).findAll(text).count()
                } else {
                    0
                }
            return maxOf(pinnedCount, base + full)
        }
        return Regex("^\\s*test\\(", RegexOption.MULTILINE).findAll(text).count()
    }

    private fun requiredLeafNamesFor(fileName: String): List<String> {
        if (fileName != RELAY_FILE_NAME) return emptyList()
        return if (System.getenv("RELAY_CHECK_PROFILE") == "full") {
            RELAY_ORDINARY_LEAF_NAMES + RELAY_FULL_EXTRA_LEAF_NAMES
        } else {
            RELAY_ORDINARY_LEAF_NAMES
        }
    }

    private data class TapTreeScan(
        val passingLeaves: Set<String>,
        val skipTodoDirectives: Int,
    )

    private class TapTreeState {
        val leaves = mutableSetOf<String>()
        val openIndents = mutableSetOf<Int>()
        val withChildren = mutableSetOf<Int>()
        var skipTodoCount = 0

        private fun unescapeTapText(text: String): String = text.replace("\\#", "#").replace("\\\\", "\\")

        fun markParents(childIndent: Int) {
            openIndents.filter { it < childIndent }.forEach { withChildren.add(it) }
        }

        fun openSubtest(indent: Int) {
            markParents(indent)
            openIndents.add(indent)
            withChildren.remove(indent)
        }

        fun closeResult(
            indent: Int,
            status: String,
            rawTitle: String,
            isSuite: Boolean,
            hasDirective: Boolean,
        ) {
            if (hasDirective) skipTodoCount++
            markParents(indent)
            val isPassingLeaf = status == "ok" && indent !in withChildren && !isSuite
            openIndents.remove(indent)
            withChildren.remove(indent)
            if (isPassingLeaf && rawTitle.isNotEmpty() && !hasDirective) {
                leaves.add(unescapeTapText(rawTitle))
            }
        }
    }

    private fun scanTapTree(tap: String): TapTreeScan {
        val lines = tap.lines()
        val subtestLine = Regex("^(\\s*)# Subtest: .*$")
        val resultLine = Regex("^(\\s*)(ok|not ok) \\d+(?: - (.+))?$", RegexOption.DOT_MATCHES_ALL)
        val planLine = Regex("^(\\s*)1\\.\\.\\d+$")
        val state = TapTreeState()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val subMatch = subtestLine.matchEntire(line)
            val resMatch = if (subMatch == null) resultLine.matchEntire(line) else null
            val planMatch = if (subMatch == null && resMatch == null) planLine.matchEntire(line) else null
            i =
                when {
                    subMatch != null -> {
                        state.openSubtest(subMatch.groupValues[1].length)
                        i + 1
                    }

                    planMatch != null -> {
                        state.markParents(planMatch.groupValues[1].length)
                        i + 1
                    }

                    resMatch != null -> {
                        val indent = resMatch.groupValues[1].length
                        val (nextIdx, isSuite) = NodeTap.diagnosticBlock(lines, i + 1, indent)
                        state.closeResult(
                            indent = indent,
                            status = resMatch.groupValues[2],
                            rawTitle = resMatch.groupValues[3].trim(),
                            isSuite = isSuite,
                            hasDirective = NodeTap.hasSkippedOrTodoResult(line),
                        )
                        nextIdx
                    }

                    else -> {
                        i + 1
                    }
                }
        }
        return TapTreeScan(state.leaves, state.skipTodoCount)
    }

    private fun missingPassingLeaves(
        passingLeaves: Set<String>,
        requiredLeafNames: List<String>,
    ): List<String> {
        if (requiredLeafNames.isEmpty()) return emptyList()
        return requiredLeafNames.filterNot { it in passingLeaves }
    }

    private fun isSupportedNodeVersion(versionText: String): Boolean {
        val m = Regex("^v(\\d+)\\.(\\d+)\\.(\\d+)").find(versionText.trim()) ?: return false
        val major = m.groupValues[1].toIntOrNull() ?: return false
        val minor = m.groupValues[2].toIntOrNull() ?: return false
        return (major == 18 && minor >= 17) || major >= 20
    }

    private fun countTopLevelNotOk(
        lines: List<String>,
        planIdx: Int,
        planCount: Int,
    ): Int? {
        val topLevelResult = Regex("^(ok|not ok) (\\d+)(?:\\s.*)?$", RegexOption.DOT_MATCHES_ALL)
        val topLevelIds = mutableListOf<Int>()
        var topLevelNotOk = 0
        for (i in 0 until planIdx) {
            val match = topLevelResult.matchEntire(lines[i]) ?: continue
            val id = match.groupValues[2].toIntOrNull() ?: return null
            if (match.groupValues[1] == "not ok") topLevelNotOk++
            topLevelIds.add(id)
        }
        return if (topLevelIds.size == planCount && topLevelIds == (1..planCount).toList()) topLevelNotOk else null
    }

    private fun parseTapFooterCounts(footer: List<String>): Map<String, Int>? {
        val counts = mutableMapOf<String, Int>()
        val counterLine = Regex("^# (tests|suites|pass|fail|cancelled|skipped|todo) (\\d+)$")
        val durationLine = Regex("^# duration_ms [0-9]+(?:\\.[0-9]+)?$")
        var sawDuration = false
        var valid = footer.isNotEmpty()
        for (line in footer) {
            val match = counterLine.matchEntire(line)
            if (match != null) {
                val key = match.groupValues[1]
                if (counts.containsKey(key)) valid = false else counts[key] = match.groupValues[2].toInt()
            } else if (durationLine.matches(line)) {
                if (sawDuration) valid = false else sawDuration = true
            } else {
                valid = false
            }
        }
        val required = setOf("tests", "suites", "pass", "fail", "cancelled", "skipped", "todo")
        return if (valid && sawDuration && counts.keys.containsAll(required)) counts else null
    }

    private fun findUniqueTapPlan(
        lines: List<String>,
        end: Int,
    ): Pair<Int, Int>? {
        val topLevelPlan = Regex("^1\\.\\.(\\d+)$")
        val planMatches =
            (0..end).mapNotNull { idx ->
                topLevelPlan.matchEntire(lines[idx])?.let { match ->
                    match.groupValues[1].toIntOrNull()?.let { count -> idx to count }
                }
            }
        return planMatches.singleOrNull()
    }

    private fun isTapSummaryConsistent(
        counts: Map<String, Int>,
        planCount: Int,
        topLevelNotOk: Int,
    ): Boolean {
        val invalidZeroPlan = (counts["tests"] ?: 0) > 0 && planCount == 0
        val unaccountedNotOk = topLevelNotOk > 0 && (counts["fail"] ?: 0) == 0 && (counts["cancelled"] ?: 0) == 0
        return !invalidZeroPlan && !unaccountedNotOk
    }

    private fun parseTerminalTapSummary(tap: String): Map<String, Int> {
        val lines = tap.lines()
        val end = lines.indexOfLast { it.isNotBlank() }
        val plan = if (end >= 0) findUniqueTapPlan(lines, end) else null
        val counts =
            if (plan == null) {
                null
            } else {
                val (planIdx, planCount) = plan
                val topLevelNotOk = countTopLevelNotOk(lines, planIdx, planCount)
                val parsed = if (topLevelNotOk != null) parseTapFooterCounts(lines.subList(planIdx + 1, end + 1)) else null
                parsed?.takeIf { isTapSummaryConsistent(it, planCount, checkNotNull(topLevelNotOk)) }
            }
        return counts ?: emptyMap()
    }

    private fun writeRelaySummary(
        tapDir: File,
        result: EditorJsFileResult,
    ) {
        val tapFile = File(tapDir, "${result.file}.tap")
        val props = Properties()
        props.setProperty("file", result.file)
        props.setProperty("floor", result.floor.toString())
        props.setProperty("exit", (result.exit ?: 1).toString())
        props.setProperty("tests", (result.tests ?: -1).toString())
        props.setProperty("pass", (result.pass ?: -1).toString())
        props.setProperty("fail", (result.fail ?: -1).toString())
        props.setProperty("cancelled", (result.cancelled ?: -1).toString())
        props.setProperty("skipped", (result.skipped ?: -1).toString())
        props.setProperty("todo", (result.todo ?: -1).toString())
        props.setProperty("tapSha256", sha256Hex(tapFile.readBytes()))
        File(tapDir, RELAY_SUMMARY_FILE).outputStream().use { out ->
            props.store(out, "Validated fixedPortRelayJsTest producer summary")
        }
    }

    private fun validateRelayProps(
        props: Properties,
        pinnedLeaves: List<String>,
        summaryFile: File,
    ): Triple<Int, Int, String> {
        val fileName = props.getProperty("file")
        val floor = props.getProperty("floor")?.toIntOrNull()
        val exit = props.getProperty("exit")?.toIntOrNull()
        val expectedSha = props.getProperty("tapSha256")
        val valid =
            fileName == RELAY_FILE_NAME &&
                floor != null &&
                floor >= pinnedLeaves.size &&
                exit != null &&
                !expectedSha.isNullOrBlank()
        if (!valid) {
            throw GradleException("editorJsTest FAILED — corrupt relay summary in ${summaryFile.path}")
        }
        return Triple(checkNotNull(floor), checkNotNull(exit), checkNotNull(expectedSha))
    }

    private fun relayCountsMatch(
        parsed: EditorJsFileResult,
        props: Properties,
    ): Boolean =
        parsed.tests == props.getProperty("tests")?.toIntOrNull() &&
            parsed.pass == props.getProperty("pass")?.toIntOrNull() &&
            parsed.fail == props.getProperty("fail")?.toIntOrNull() &&
            parsed.cancelled == props.getProperty("cancelled")?.toIntOrNull() &&
            parsed.skipped == props.getProperty("skipped")?.toIntOrNull() &&
            parsed.todo == props.getProperty("todo")?.toIntOrNull()

    private fun importValidatedRelayResult(
        relayDir: File,
        combinedTapDir: File,
    ): EditorJsFileResult {
        val summaryFile = File(relayDir, RELAY_SUMMARY_FILE)
        val relayTapFile = File(relayDir, "$RELAY_FILE_NAME.tap")
        if (!summaryFile.isFile || !relayTapFile.isFile) {
            throw GradleException(
                "editorJsTest FAILED — missing validated relay evidence under ${relayDir.path} " +
                    "(expected $RELAY_SUMMARY_FILE and $RELAY_FILE_NAME.tap)",
            )
        }
        val props = Properties().apply { summaryFile.inputStream().use { load(it) } }
        val pinnedLeaves = requiredLeafNamesFor(RELAY_FILE_NAME)
        val (floor, exit, expectedSha) = validateRelayProps(props, pinnedLeaves, summaryFile)
        val tapBytes = relayTapFile.readBytes()
        val parsed = readTap(RELAY_FILE_NAME, floor, exit, tapBytes.toString(Charsets.UTF_8), pinnedLeaves)
        val mismatchMessage =
            when {
                sha256Hex(tapBytes) != expectedSha -> {
                    "editorJsTest FAILED — relay TAP digest mismatch in ${relayTapFile.path}"
                }

                !relayCountsMatch(parsed, props) -> {
                    "editorJsTest FAILED — relay TAP counts disagree with ${summaryFile.path}"
                }

                else -> {
                    null
                }
            }
        if (mismatchMessage != null) throw GradleException(mismatchMessage)
        File(combinedTapDir, "$RELAY_FILE_NAME.tap").writeBytes(tapBytes)
        return parsed
    }

    private fun readTap(
        name: String,
        floor: Int,
        exit: Int,
        tap: String,
        requiredLeafNames: List<String> = emptyList(),
    ): EditorJsFileResult {
        val summary = parseTerminalTapSummary(tap)
        val tree = scanTapTree(tap)
        return EditorJsFileResult(
            name,
            floor,
            exit = exit,
            tests = summary["tests"],
            pass = summary["pass"],
            fail = summary["fail"],
            cancelled = summary["cancelled"],
            skipped = summary["skipped"],
            todo = summary["todo"],
            skipTodoDirectives = tree.skipTodoDirectives,
            missingLeaves = missingPassingLeaves(tree.passingLeaves, requiredLeafNames),
        )
    }

    private fun report(
        results: List<EditorJsFileResult>,
        tapDir: File,
        tapDisplayPath: String,
    ) {
        // The trace the swallowed INHERIT never let into a log: one line per file, then the
        // total, in the BUILD LOG where the gate's grep and the human both read.
        for (result in results) logger.lifecycle("editorJsTest: {}", result.line())
        logger.lifecycle(
            "editorJsTest: total: tests {} pass {} fail {} cancelled {} skipped {} todo {} across {} file(s), {} hung, {} not run",
            results.sumOf { it.tests ?: 0 },
            results.sumOf { it.pass ?: 0 },
            results.sumOf { it.fail ?: 0 },
            results.sumOf { it.cancelled ?: 0 },
            results.sumOf { it.skipped ?: 0 },
            results.sumOf { it.todo ?: 0 },
            results.size,
            results.count { it.hungAfterSeconds != null },
            results.count { it.notRun },
        )
        val offenders = results.mapNotNull { it.offence() }
        if (offenders.isNotEmpty()) {
            val archiveAttempt = runCatching { preserveFailedTapFiles(tapDir, results) }
            val preserved = archiveAttempt.getOrNull()
            val preservedNote = if (preserved != null) "; preserved under ${preserved.absolutePath}" else ""
            val failure =
                GradleException(
                    "editorJsTest FAILED — ${offenders.size} of ${results.size} file(s) offended (per-file TAP under " +
                        "$tapDisplayPath$preservedNote):\n  " + offenders.joinToString("\n  "),
                )
            archiveAttempt.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    /**
     * Archives offending `.tap` reports outside `tapDir` before failing so a subsequent incremental
     * cycle or retry calling `resetTapDirectory(tapDir)` cannot overwrite the failed run's evidence.
     */
    private fun preserveFailedTapFiles(
        tapDir: File,
        results: List<EditorJsFileResult>,
    ): File? {
        val offendingNames = results.filter { it.offence() != null }.map { "${it.file}.tap" }
        val archiveParent = tapDir.parentFile ?: return null
        val archiveDir =
            archiveParent.resolve(
                "${tapDir.name}-failed/${System.currentTimeMillis()}-${ProcessHandle.current().pid()}",
            )
        var copied = 0
        for (tapName in offendingNames) {
            val source = tapDir.resolve(tapName)
            if (!Files.isSymbolicLink(source.toPath()) && source.isFile) {
                archiveDir.mkdirs()
                source.copyTo(archiveDir.resolve(tapName), overwrite = true)
                copied += 1
            }
        }
        return if (copied > 0) archiveDir else null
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
        val skipped: Int? = null,
        val todo: Int? = null,
        val skipTodoDirectives: Int = 0,
        val missingLeaves: List<String> = emptyList(),
        val hungAfterSeconds: Long? = null,
        val notRun: Boolean = false,
    )

    /** The per-file lifecycle line for the build log: counts, plus which bound fired when one did. */
    private fun EditorJsFileResult.line(): String {
        val counts =
            "tests ${tests ?: "?"} pass ${pass ?: "?"} fail ${fail ?: "?"} " +
                "cancelled ${cancelled ?: "?"} skipped ${skipped ?: "?"} todo ${todo ?: "?"}"
        return when {
            notRun -> "$file: NOT RUN — the whole-task bound expired"
            hungAfterSeconds != null -> "$file: $counts — HUNG after $hungAfterSeconds s, killed"
            else -> "$file: $counts"
        }
    }

    private fun EditorJsFileResult.hasIncompleteSummary(): Boolean = listOf(tests, pass, fail, cancelled, skipped, todo).any { it == null }

    private fun EditorJsFileResult.countOffence(): String? =
        when {
            (fail ?: 0) > 0 -> "$file reported $fail failing test(s)"
            (cancelled ?: 0) > 0 -> "$file reported $cancelled cancelled test(s)"
            (skipped ?: 0) > 0 -> "$file reported $skipped skipped test(s)"
            (todo ?: 0) > 0 -> "$file reported $todo todo test(s)"
            skipTodoDirectives > 0 -> "$file reported $skipTodoDirectives TAP SKIP/TODO directive(s)"
            else -> null
        }

    /** Why this file fails the task, most specific reason first; null when it ran clean and complete. */
    private fun EditorJsFileResult.offence(): String? =
        when {
            notRun -> {
                "$file NOT RUN — the ${parameters.taskMinutes.get()}-minute whole-task bound expired"
            }

            hungAfterSeconds != null -> {
                "$file HUNG after $hungAfterSeconds s (per-file bound ${parameters.fileSeconds.get()} s) — killed"
            }

            countOffence() != null -> {
                countOffence()
            }

            hasIncompleteSummary() -> {
                "$file exited $exit with incomplete TAP summary " +
                    "(tests=$tests pass=$pass fail=$fail cancelled=$cancelled skipped=$skipped todo=$todo)"
            }

            checkNotNull(tests) < floor || checkNotNull(pass) < floor -> {
                "$file reported tests=$tests pass=$pass, below the static floor of $floor test registrations"
            }

            pass != tests -> {
                "$file reported pass=$pass != tests=$tests"
            }

            missingLeaves.isNotEmpty() -> {
                "$file missed ${missingLeaves.size} expected passing leaf test(s): " +
                    missingLeaves.take(5).joinToString(", ")
            }

            (exit ?: 1) != 0 -> {
                "$file exited $exit with every reported test passing"
            }

            else -> {
                null
            }
        }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val OWNER_DIRECTORY = ".editor-js-test-owners"

        fun <T> withOutputOwnership(
            tapDir: File,
            action: () -> T,
        ): T {
            val parent = tapDir.parentFile
            val suite = File(parent, ".editor-js-test.owner").toPath()
            return OwnedProcessRun().withRecord(suite) {
                // A killed build releases the suite lock before its payloads stop. Reap them before
                // touching reports, including relay records written by an older split-fork invocation.
                recordedRuns(tapDir).forEach { record -> OwnedProcessRun().withRecord(record) {} }
                action()
            }
        }

        fun recordedRuns(tapDir: File): List<Path> =
            listOf(OWNER_DIRECTORY, ".editor-js-test-relay-owners").flatMap { name ->
                val directory = File(tapDir.parentFile, name).toPath()
                if (Files.isDirectory(directory)) {
                    Files.newDirectoryStream(directory, "*.owner").use { it.toList() }
                } else {
                    emptyList()
                }
            }

        fun resetTapDirectory(tapDir: File) {
            if (tapDir.exists() && !tapDir.deleteRecursively()) throw GradleException("Could not clear TAP evidence under $tapDir")
            if (!tapDir.mkdirs() && !tapDir.isDirectory) throw GradleException("Could not create TAP directory at $tapDir")
        }

        const val RELAY_FILE_NAME = "dashboard-relay-check.test.mjs"
        const val RELAY_SUMMARY_FILE = "relay-summary.properties"
        private const val POOL_DRAIN_SECONDS = 15L

        val RELAY_ORDINARY_LEAF_NAMES =
            listOf(
                "slot lease: a slot is handed back only after its child is gone and its port can be bound",
                "slot lease: a holder that outlives its child keeps the slot until its port can be bound",
                "slot lease: a port that never frees keeps its slot leased, and the release gives up at its bound",
                "slot lease: a relay that does not become ready is stopped before its start fails",
                "slot lease: every slot of a block is settled, and the block's own failure is the one reported",
                "slot lease: no port is taken from a slot that is still leased",
                "slot lease: the lease set and the counter are each touched in one place",
                "slot lease: readiness that is delivered after the start deadline starts nothing",
                "slot lease: a relay that became ready in time stays started when it says so again after the deadline",
                "slot lease: a port seen free only after the budget keeps its slot leased: the retry came late",
                "slot lease: a port seen free only after the budget keeps its slot leased: the first probe came late",
                "slot lease: the budget is the lease's, not each port's: a second port seen free after it keeps the slot leased",
                "slot lease: a body that rejects before it names a port rejects its block with that reason, whatever its value",
                "slot lease: a body that rejects after it named its port rejects its block with that reason, whatever its value",
                "slot lease: a body that rejects and a cleanup that fails: " +
                    "the body's reason first, the cleanup's added, whatever the reason is",
                "slot lease: a lease cannot change how its release probes: " +
                    "the block's release is given children, ports and the wait, nothing else",
                "slot lease: the start is decided once: " +
                    "whatever the child does first, no callback after the outcome reads the clock, kills or settles",
                "slot lease: the combined report is one safe text for any body reason: " +
                    "the body's text first, the whole cleanup after it, carried by an Error",
                "slot lease: the combined report converts every cleanup reason the same way, " +
                    "in lease order, after a body that failed or returned",
                "usage refusals: no arguments, a pasted dpk key, an unreachable relay",
                "A.1 the reference relay is clean at both terminal states",
                "A.1b a relay that does not host the client's files",
                "A.4 every rule turns red when its behavior is removed (the G2 ledger)",
                "A.4 late-frame plant: small chunks on a non-stream file route " +
                    "do not trip the answer timer, while stream chunks still delay",
                "C2 a missing or doubled subcheck makes the run refuse to be complete",
                "#1124 R7 the end user's id is MANUAL on every run: the tool neither sends nor judges it (T1-T4, E-2 to E-5)",
                "C2 the matrix: every mandatory subcheck is owed its verdict and its pass",
                "H3: the hop verdict stays MANUAL under --through-hops",
                "printSetup: the manifest flow is one claim per run",
                "D6 the observation contract refuses every fault it exists to catch",
                "R18.ordered-completion: the verdict waits for the stream's end",
                "TLS: the full profile verifies the relay's own TLS handshake upstream",
                "TLS qualification guard: tls-case-only",
                "TLS qualification guard: tls-refused-request-only",
                "TLS qualification guard: tls-missing-connected",
                "TLS qualification guard: tls-unpublished-token (the r8 counterexample)",
                "TLS qualification guard: tls-issued-token-wrong-exchange (the r9 counterexample)",
                "TLS qualification guard: tls-driven-token-wrong-exchange (the r10 counterexample)",
                "TLS qualification mutation red: binding removed, the r9 defect returns",
                "TLS qualification guard: tls-driven-token-concurrent-exchange (the r11 counterexample)",
                "TLS qualification guard: tls-driven-record-delayed (the r11 honest control)",
                "TLS qualification guard: a second same-status line in the window (the r11 ambiguity refusal)",
                "TLS qualification mutation red: association removed, the concurrent copy is measured",
                "R9.connect-timer: the --expect-pending-connect probe measures the ceiling honestly",
                "R9.connect-timer qualification guard: probe-wrong-request",
                "R9.connect-timer qualification guard: probe-wrong-correlation",
                "R9.connect-timer qualification guard: probe-negative-release",
                "R9.connect-timer qualification guard: probe-no-log",
                "R9.connect-timer qualification guard: probe-invalid-completed (the r8 counterexample)",
                "R9.connect-timer qualification guard: probe-invalid-read (the r8 counterexample)",
                "R9.connect-timer qualification guard: probe-duplicate-release-invalid (the r9 counterexample)",
                "R9.connect-timer qualification guard: probe-duplicate-dial (the r9 counterexample)",
                "R9.connect-timer qualification guard: probe-write-after-release (the r9 counterexample)",
            )

        val RELAY_FULL_EXTRA_LEAF_NAMES =
            listOf(
                "A.4 historical relay: the pre-#1119 build must fail (full section only)",
                "A.1 full profile: production timers, --slow, --observations, TLS upstream",
                "TLS qualification guard: a second exchange re-wears the driven token, " +
                    "its line and record omitted (the #1154 counterexample)",
                "TLS qualification guard: the same omissions, nothing re-worn (the #1154 omission control)",
                "TLS qualification guard: a second same-status exchange the fixture served " +
                    "on its trusted listener (the #1154 two-line window)",
                "TLS qualification guard: an honest refusal whose log line stands twice (the #1154 duplicate line)",
                "TLS qualification guard: the relay trusts both certificates and its line stands twice " +
                    "(the #1154 duplicate line, accepted certificate)",
                "TLS qualification guard: a second request on the untrusted listener only contains the token " +
                    "(the #1154 incidental token)",
                "TLS qualification guard: the incidental token with the driven line omitted " +
                    "(the #1154 incidental token, line omitted)",
                "TLS qualification guard: the exact driven body sent twice, the driven line omitted " +
                    "(the #1154 two exact matches, line omitted)",
                "TLS qualification guard: an exact match beside a trusted record the fixture did not keep whole " +
                    "(the #1154 exact match beside an undecidable record)",
                "TLS qualification guard: the counterexample with a body the fixture did not keep whole " +
                    "(the #1154 undecidable body)",
                "TLS qualification guard: an honest refusal checked without the relay's log (the #1154 run without a log)",
                "TLS qualification guard: a refusal is certified only by the one line the final read shows " +
                    "(the #1154 final read)",
                "TLS qualification guard: the relay dials the fixture twice for the driven request (the #1154 second dial)",
                "TLS qualification guard: the driven request is dialed to another server the relay does not trust " +
                    "(the #1154 zero dials)",
                "TLS qualification mutation red: the fixture's removal cut out, the counterexample is measured (#1154)",
            )
    }
}

data class BoundedProbeResult(
    val ok: Boolean,
    val stdoutBytes: ByteArray,
    val stderrText: String,
    val note: String,
)

fun sha256HexBytes(bytes: ByteArray): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

fun sha256FileFingerprint(file: File): Pair<Boolean, String> =
    try {
        val canonical = file.canonicalFile
        if (!canonical.isFile) {
            false to "MISSING:${canonical.path}"
        } else {
            true to "${canonical.path}|sha256=${sha256HexBytes(canonical.readBytes())}"
        }
    } catch (e: IOException) {
        false to "ERROR:${e.javaClass.simpleName}:${e.message}"
    } catch (e: SecurityException) {
        false to "ERROR:${e.javaClass.simpleName}:${e.message}"
    }

fun findExecutableOnPath(name: String): File? =
    System
        .getenv("PATH")
        ?.split(File.pathSeparator)
        ?.asSequence()
        ?.map { File(it, name) }
        ?.firstOrNull { it.canExecute() }

fun runBoundedProbe(
    command: List<String>,
    workDir: File? = null,
    timeoutSeconds: Long = 10L,
): BoundedProbeResult {
    val parent =
        layout.buildDirectory
            .dir("tmp/editor-js-probes")
            .get()
            .asFile
            .toPath()
    val scratch = Files.createTempDirectory(Files.createDirectories(parent), "run-")
    val stdout = scratch.resolve("stdout")
    val stderr = scratch.resolve("stderr")
    return try {
        val exit =
            OwnedProcessRun().run(
                command = command,
                directory = workDir?.toPath() ?: Path.of("").toAbsolutePath(),
                log = stdout,
                bound = Duration.ofSeconds(timeoutSeconds),
                record = scratch.resolve("owner"),
                stderr = stderr,
            )
        val errors = Files.readString(stderr).trim()
        val note = if (exit == 0) "OK" else "EXIT=$exit:$errors"
        BoundedProbeResult(exit == 0, Files.readAllBytes(stdout), errors, note)
    } catch (timeout: OwnedProcessRun.TimedOut) {
        if (timeout.suppressed.isNotEmpty()) throw GradleException("probe cleanup failed after timeout: ${command.first()}", timeout)
        BoundedProbeResult(false, ByteArray(0), "", "TIMEOUT")
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw GradleException("probe interrupted: ${command.firstOrNull().orEmpty()}", e)
    } catch (e: IOException) {
        BoundedProbeResult(false, ByteArray(0), "", "ERROR:${e.javaClass.simpleName}:${e.message}")
    } catch (e: SecurityException) {
        BoundedProbeResult(false, ByteArray(0), "", "ERROR:${e.javaClass.simpleName}:${e.message}")
    } finally {
        if (!Files.exists(scratch.resolve("owner"))) scratch.toFile().deleteRecursively()
    }
}

private val opensslIncludeRegex = Regex("^\\s*\\.include(?:\\s*=\\s*|\\s+)(.+?)\\s*$")
private val opensslDirectiveRegex = Regex("^\\s*\\.[a-zA-Z_].*$")
private val opensslEnvRefRegex = Regex("\\$(?:\\{|\\()?[Ee][Nn][Vv]::")
private val opensslExternalModuleRegex = Regex("^\\s*(?:[^#=:]+::\\s*)?(?:module|dynamic_path|engines|activate)\\s*=")

private fun unquoteOpensslIncludeArg(rawArg: String): String? {
    val quote = rawArg[0]
    val closeIdx = rawArg.indexOf(quote, 1)
    if (closeIdx <= 1) return null
    val trailing = rawArg.substring(closeIdx + 1).trim()
    val trailingOk = trailing.isEmpty() || trailing.startsWith("#")
    return if (trailingOk) rawArg.substring(1, closeIdx) else null
}

private fun parseOpensslIncludeTarget(rawArg: String): File? {
    if (rawArg.contains('$') || rawArg.contains('\\')) return null
    val rawTarget =
        if (rawArg.startsWith("\"") || rawArg.startsWith("'")) {
            unquoteOpensslIncludeArg(rawArg)
        } else {
            val noComment = rawArg.substringBefore('#').trim()
            noComment.takeIf { it.isNotEmpty() && it.none { c -> c.isWhitespace() || c == '"' || c == '\'' } }
        }
    return rawTarget
        ?.takeIf { it.isNotEmpty() }
        ?.let(::File)
        ?.takeIf { it.isAbsolute }
}

private fun scanOpensslConfigLines(
    text: String,
    visitInclude: (File) -> Boolean,
): Boolean {
    for (line in text.lines()) {
        if (line.trimEnd().endsWith("\\")) return false
        val trimmedStart = line.trimStart()
        val isComment = trimmedStart.startsWith("#")
        if (!isComment) {
            val disallowed =
                opensslEnvRefRegex.containsMatchIn(line) ||
                    opensslExternalModuleRegex.containsMatchIn(line)
            val includeMatch = opensslIncludeRegex.matchEntire(line)
            val lineOk =
                when {
                    disallowed -> false
                    includeMatch != null -> parseOpensslIncludeTarget(includeMatch.groupValues[1].trim())?.let(visitInclude) ?: false
                    opensslDirectiveRegex.matches(line) -> false
                    else -> true
                }
            if (!lineOk) return false
        }
    }
    return true
}

private fun canonicalFileOrNull(file: File): File? =
    try {
        file.canonicalFile
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

private fun walkOpensslConfigDirectory(
    canonical: File,
    key: String,
    visited: MutableMap<String, String>,
): Boolean {
    val children = canonical.listFiles()?.sortedBy { it.name } ?: return false
    visited[key] = "DIR:${children.joinToString(",") { it.name }}"
    val confFiles = children.filter { it.isFile && (it.name.endsWith(".cnf") || it.name.endsWith(".conf")) }
    return confFiles.all { walkOpensslConfigNode(it, visited) }
}

private fun walkOpensslConfigNode(
    file: File,
    visited: MutableMap<String, String>,
): Boolean {
    val canonical = canonicalFileOrNull(file) ?: return false
    val key = canonical.path
    return when {
        visited.containsKey(key) -> true
        !canonical.exists() -> true.also { visited[key] = "ABSENT" }
        canonical.isDirectory -> walkOpensslConfigDirectory(canonical, key, visited)
        else -> walkOpensslConfigFile(canonical, key, visited)
    }
}

private fun walkOpensslConfigFile(
    canonical: File,
    key: String,
    visited: MutableMap<String, String>,
): Boolean {
    val (ok, fp) = sha256FileFingerprint(canonical)
    if (!ok) return false
    visited[key] = fp
    val text =
        try {
            canonical.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
    return scanOpensslConfigLines(text) { target -> walkOpensslConfigNode(target, visited) }
}

fun fingerprintOpensslConfigTree(rootConfig: File): Pair<Boolean, String> {
    if (!rootConfig.exists()) return true to "ABSENT:${rootConfig.path}"
    val visited = linkedMapOf<String, String>()
    val ok = walkOpensslConfigNode(rootConfig, visited)
    val summary =
        if (!ok) {
            "UNREADABLE:${rootConfig.path}"
        } else {
            visited.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }
        }
    return ok to summary
}

fun probeOpensslFingerprint(openssl: File?): Pair<Boolean, String> {
    if (openssl == null) return false to "MISSING"
    val (binOk, binFp) = sha256FileFingerprint(openssl)
    val ver = runBoundedProbe(listOf(openssl.absolutePath, "version", "-a"))
    val dir = runBoundedProbe(listOf(openssl.absolutePath, "version", "-d"))
    val dirText = dir.stdoutBytes.toString(Charsets.UTF_8).trim()
    val opensslDir = Regex("OPENSSLDIR:\\s*\"([^\"]+)\"").find(dirText)?.groupValues?.get(1)
    val confEnv = System.getenv("OPENSSL_CONF")
    val (confOk, confFp) =
        when {
            confEnv != null && confEnv.isEmpty() -> false to "EMPTY_OPENSSL_CONF"
            !confEnv.isNullOrEmpty() -> fingerprintOpensslConfigTree(File(confEnv))
            !opensslDir.isNullOrEmpty() -> fingerprintOpensslConfigTree(File(opensslDir, "openssl.cnf"))
            else -> false to "UNKNOWN_CONF"
        }
    val ok = binOk && ver.ok && dir.ok && confOk
    val fp =
        listOf(
            "bin=$binFp",
            "ver=${if (ver.ok) ver.stdoutBytes.toString(Charsets.UTF_8).trim() else ver.note}",
            "conf=$confFp",
            "mod=${System.getenv("OPENSSL_MODULES").orEmpty()}",
        ).joinToString("|")
    return ok to fp
}

fun probeHistoricalRelayBlobFingerprint(repoRoot: File): Pair<Boolean, String> {
    val res = runBoundedProbe(listOf("git", "show", "7f52ca0c6:examples/dashboard-proxy/proxy.mjs"), repoRoot)
    return if (!res.ok || res.stdoutBytes.isEmpty()) {
        false to "MISSING:${res.note}"
    } else {
        true to sha256HexBytes(res.stdoutBytes)
    }
}

fun hasExternalJsTestOverrides(): Boolean =
    System.getenv().keys.any { key ->
        key.startsWith("RELAY_") ||
            (key.startsWith("DP_") && key != "DP_PREGATE_RUN") ||
            key.startsWith("NODE_") ||
            key.startsWith("OPENSSL_") ||
            key.startsWith("SLOT_GUARD_") ||
            key == "PROXY_UNDER_TEST" ||
            key == "DASHBOARD_KEY"
    }

data class NodeProbeSnapshot(
    val ok: Boolean,
    val fingerprint: String,
    val versionText: String,
    val parallelism: Int?,
    val envProbeOk: Boolean,
    val envProbeFingerprint: String,
)

private val nodeEnvProbeJs =
    "const fs=require('fs'),os=require('os'),p=require('path');" +
        "const t=os.tmpdir();const d=fs.mkdtempSync(p.join(t,'dp-editorjs-probe-'));" +
        "fs.rmSync(d,{recursive:true,force:true});" +
        "const par=typeof os.availableParallelism==='function'?os.availableParallelism():0;" +
        "process.stdout.write(JSON.stringify({" +
        "par,tmpdir:t," +
        "dtf:Intl.DateTimeFormat().resolvedOptions()," +
        "nf:Intl.NumberFormat().resolvedOptions()," +
        "col:Intl.Collator().resolvedOptions()" +
        "}));"

fun probeNodeSnapshot(node: File?): NodeProbeSnapshot {
    if (node == null) {
        return NodeProbeSnapshot(false, "MISSING", "MISSING", null, false, "UNAVAILABLE")
    }
    val (binOk, binFp) = sha256FileFingerprint(node)
    val ver = runBoundedProbe(listOf(node.absolutePath, "--version"))
    val envProbe = runBoundedProbe(listOf(node.absolutePath, "-e", nodeEnvProbeJs))
    val verText = if (ver.ok) ver.stdoutBytes.toString(Charsets.UTF_8).trim() else "PROBE_FAILED:${ver.note}"
    val envJson = if (envProbe.ok) envProbe.stdoutBytes.toString(Charsets.UTF_8) else ""
    val parVal =
        Regex("\"par\":(\\d+)")
            .find(envJson)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
    val envOk = envProbe.ok && parVal != null && parVal >= 0 && envJson.startsWith("{") && envJson.endsWith("}")
    val envFp = if (envOk) "OK:$envJson" else "FAILED:${envProbe.note}"
    return NodeProbeSnapshot(
        ok = binOk && ver.ok && envOk,
        fingerprint = "$binFp|ver=$verText|par=${parVal ?: envProbe.note}",
        versionText = verText,
        parallelism = parVal,
        envProbeOk = envOk,
        envProbeFingerprint = envFp,
    )
}

private fun localeEnvFingerprint(): String =
    System
        .getenv()
        .entries
        .filter { (key, _) -> key == "LANG" || key == "LANGUAGE" || key == "TZ" || key.startsWith("LC_") }
        .sortedBy { it.key }
        .joinToString("|") { (k, v) -> "$k=$v" }

private fun EditorJsTask.wireEditorJsExtraInputs(
    includesRelay: Boolean,
    includesOrdinary: Boolean,
) {
    if (includesRelay) {
        extraInputs.from(
            rootProject.fileTree("examples/dashboard-relay-check"),
            rootProject.file("examples/dashboard-proxy/proxy.mjs"),
        )
    }
    if (includesOrdinary) {
        extraInputs.from(
            fileTree("src/test/js") { exclude(EditorJsWork.RELAY_FILE_NAME) },
            fileTree("src/test/resources"),
            fileTree("src/main/resources/static"),
            file("src/main/resources/templates/pipelines/editor.html"),
            file("src/main/resources/templates/partials/dashboard-refreshes.html"),
            file("src/main/kotlin/co/datapipelines/web/ui/DashboardWorkspaceController.kt"),
            file("src/main/kotlin/co/datapipelines/web/ui/PipelineWorkspaceController.kt"),
            file("src/main/kotlin/co/datapipelines/web/ui/TemplateWorkspaceController.kt"),
            file("src/main/kotlin/co/datapipelines/web/ui/VisualizationWorkspaceModel.kt"),
            rootProject.file("tests/browser-tests/src/test/kotlin/co/datapipelines/browser/SiteRhythmBrowserTest.kt"),
            rootProject.fileTree("examples/dashboard-embed"),
            rootProject.file("examples/dashboard-proxy/proxy.mjs"),
            rootProject.fileTree("modules/js-rendered/src/main/resources"),
            rootProject.fileTree("modules/js-rendered/src/test/js/types"),
            rootProject.fileTree("modules/js-rendered/src/test/fixtures"),
        )
    }
}

private data class SuiteProbeBundle(
    val nodeProbe: NodeProbeSnapshot,
    val opensslOk: Boolean,
    val opensslFingerprint: String,
    val historicalBlobOk: Boolean,
    val historicalBlobFingerprint: String,
    val externalOverrides: Boolean,
) {
    fun probesOk(includesRelay: Boolean): Boolean =
        nodeProbe.ok && nodeProbe.envProbeOk && (!includesRelay || (opensslOk && historicalBlobOk))

    fun renderFingerprint(
        limit: Int,
        includesRelay: Boolean,
        includesOrdinary: Boolean,
    ): String {
        val overrideNonce = if (externalOverrides) "OVERRIDE:${UUID.randomUUID()}" else "NONE"
        val relayOverlapMode =
            includesRelay && System.getenv("RELAY_CHECK_PROFILE") != "full" && (nodeProbe.parallelism ?: 0) >= 8
        return listOf(
            "node=${nodeProbe.fingerprint}",
            "nodeEnv=${nodeProbe.envProbeFingerprint}",
            "localeEnv=${localeEnvFingerprint()}",
            "openssl=$opensslFingerprint",
            "historical=$historicalBlobFingerprint",
            "workers=$limit",
            "nodeParallelism=${nodeProbe.parallelism ?: -1}",
            "relayOverlapMode=$relayOverlapMode",
            "includesRelay=$includesRelay",
            "includesOrdinary=$includesOrdinary",
            "externalOverrides=$overrideNonce",
        ).joinToString("\n")
    }
}

private fun collectSuiteProbes(
    node: File?,
    includesRelay: Boolean,
    repoRoot: File,
): SuiteProbeBundle {
    val nodeProbe = probeNodeSnapshot(node)
    val (opensslOk, opensslFp) =
        if (includesRelay) probeOpensslFingerprint(findExecutableOnPath("openssl")) else true to "N/A"
    val (histOk, histFp) =
        if (includesRelay) probeHistoricalRelayBlobFingerprint(repoRoot) else true to "N/A"
    return SuiteProbeBundle(nodeProbe, opensslOk, opensslFp, histOk, histFp, hasExternalJsTestOverrides())
}

// Both split tasks must see the same producer TAP, even when Gradle reuses either task's outputs.
// Keep the lease outside the cleaned build directory and let Gradle release it after its last consumer.
abstract class EditorJsEvidenceLease :
    BuildService<BuildServiceParameters.None>,
    AutoCloseable {
    private var lock: FileLock? = null

    @Synchronized
    fun acquire(buildDirectory: File) {
        if (lock != null) return
        val output = buildDirectory.canonicalFile
        val lockDir = Files.createDirectories(output.parentFile.toPath().resolve(".gradle"))
        val channel = FileChannel.open(lockDir.resolve("${output.name}-editor-js.lock"), CREATE, WRITE)
        try {
            lock = channel.lock()
        } finally {
            if (lock == null) channel.close()
        }
    }

    @Synchronized
    override fun close() {
        lock?.channel()?.close()
        lock = null
    }
}

val editorJsEvidenceLease = gradle.sharedServices.registerIfAbsent("webEditorJsEvidence", EditorJsEvidenceLease::class.java) {}

fun registerEditorJsSuite(
    name: String,
    suiteFiles: FileTree,
    includesRelay: Boolean,
    includesOrdinary: Boolean,
    tapSubdir: String,
    relayProducer: TaskProvider<EditorJsTask>? = null,
) = tasks.register<EditorJsTask>(name) {
    group = "verification"
    description = "Runs the pipeline-editor JS unit tests (sse parser, coercion, paging) on node --test, one process per file."

    val node = findExecutableOnPath("node")
    val fileWorkersProp = providers.gradleProperty("dp.test.js.forks").orNull?.toInt() ?: 1
    require(fileWorkersProp > 0) { "dp.test.js.forks must be positive" }
    val limit = minOf(fileWorkersProp, gradle.startParameter.maxWorkerCount)
    val allowRelayUpToDate = providers.gradleProperty("dp.relay.allowUpToDate").orNull == "true"
    val bundle = collectSuiteProbes(node, includesRelay, rootProject.projectDir)

    if (includesOrdinary) {
        inputs.dir(rootProject.file("modules/application/src/test/resources/configuration/commands"))
        inputs.file(layout.projectDirectory.file("src/main/resources/templates/admin/configuration.html"))
    }
    testFiles.from(suiteFiles)
    wireEditorJsExtraInputs(includesRelay, includesOrdinary)
    if (relayProducer != null) relayResultDirectory.set(relayProducer.flatMap { it.tapDirectory })
    tapDirectory.set(layout.buildDirectory.dir(tapSubdir))
    inputFingerprint.set(bundle.renderFingerprint(limit, includesRelay, includesOrdinary))

    val lease = editorJsEvidenceLease
    val buildDirectory = layout.buildDirectory
    usesService(lease)
    onlyIf {
        lease.get().acquire(buildDirectory.get().asFile)
        true
    }
    val probesOk = bundle.probesOk(includesRelay)
    outputs.upToDateWhen {
        node != null && probesOk && !bundle.externalOverrides && (!includesRelay || allowRelayUpToDate) &&
            EditorJsWork.recordedRuns(tapDirectory.get().asFile).isEmpty()
    }

    val nodeVersionText = bundle.nodeProbe.versionText
    doLast {
        val tapDir = tapDirectory.get().asFile
        if (node == null) {
            EditorJsWork.withOutputOwnership(tapDir) { EditorJsWork.resetTapDirectory(tapDir) }
            logger.lifecycle("editorJsTest SKIPPED — node not on PATH (install Node 18.17+ or >= 20 to run the editor JS guard)")
            return@doLast
        }
        workerExecutor.noIsolation().submit(EditorJsWork::class) {
            files.from(testFiles)
            nodePath.set(node.absolutePath)
            this.nodeVersionText.set(nodeVersionText)
            this.tapDirectory.set(this@register.tapDirectory)
            tapDisplayPath.set("build/$tapSubdir/")
            if (this@register.relayResultDirectory.isPresent) {
                this.relayResultDirectory.set(this@register.relayResultDirectory)
            }
            requireRelayFile.set(includesRelay)
            writeRelaySummary.set(includesRelay && !includesOrdinary)
            fileWorkers.set(limit)
            taskMinutes.set(EDITOR_JS_TEST_BOUND_MINUTES)
            fileSeconds.set(EDITOR_JS_FILE_BOUND_SECONDS)
        }
        if (limit == 1 || name == "fixedPortRelayJsTest") workerExecutor.await()
    }
}

// The relay fixture has its own timed process pool. Give it the first test slot, then
// let ordinary JS files, JUnit and the focused suites run together. The normal entry
// point still owns every file and publishes all TAP reports in their original directory.
val relayFileName = EditorJsWork.RELAY_FILE_NAME
val isolateRelay = file("src/test/js/$relayFileName").isFile &&
    (providers.gradleProperty("dp.test.js.forks").orNull?.toInt() ?: 1) > 1
if (isolateRelay) {
    val relay =
        registerEditorJsSuite(
            name = "fixedPortRelayJsTest",
            suiteFiles = editorJsTests.matching { include(relayFileName) },
            includesRelay = true,
            includesOrdinary = false,
            tapSubdir = "editor-js-test-relay",
        )
    registerEditorJsSuite(
        name = "editorJsTest",
        suiteFiles = editorJsTests.matching { exclude(relayFileName) },
        includesRelay = false,
        includesOrdinary = true,
        tapSubdir = "editor-js-test",
        relayProducer = relay,
    )
    val preRelayTaskNames =
        setOf(
            "compileKotlin",
            "compileJava",
            "compileTestKotlin",
            "compileTestJava",
            "processResources",
            "processTestResources",
            "classes",
            "testClasses",
            "jar",
            "bootJar",
            "detekt",
            "runKtlintCheckOverMainSourceSet",
            "runKtlintCheckOverTestSourceSet",
            "runKtlintCheckOverKotlinScripts",
            "ktlintMainSourceSetCheck",
            "ktlintTestSourceSetCheck",
            "ktlintKotlinScriptCheck",
        )
    relay.configure {
        // Let compilation, static analysis, and archive packaging finish across all subprojects
        // before fixedPortRelayJsTest acquires :modules:web's project lock. Otherwise relay runs
        // at t~15 s beside 16 multi-threaded Kotlin compilers (causing 96-thread vs 4800% CFS
        // throttling) while blocking :modules:web:compileKotlin -> :modules:app:bootJar ->
        // :tests:integration-tests:testClasses for the entire relay duration.
        rootProject.allprojects.forEach { proj ->
            mustRunAfter(proj.tasks.named { it in preRelayTaskNames })
        }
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
    registerEditorJsSuite(
        name = "editorJsTest",
        suiteFiles = editorJsTests,
        includesRelay = true,
        includesOrdinary = true,
        tapSubdir = "editor-js-test",
    )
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
 *
 * Raised to 1065 s (#1195): on a host with fewer than 8 CPUs the relay file now runs A.1 and A.4 one
 * round per CPU (their timer verdicts had depended on load on the 2-vCPU CI runner). Pinned to two
 * CPUs with the relay lock held (2026-12-12), the whole file measured 733 s, 53/53; with the same 1.45x
 * headroom that is 1063 s, rounded to 1065 s. The whole-task bound rose to 25 min by its own rule:
 * 1065 s plus the other files' 211 s is 1276 s, and ~15% margin makes it 1467 s.
 */
val EDITOR_JS_FILE_BOUND_SECONDS = 1065L

/**
 * How long ONE editor JS task runs, from its own start, before every remaining file is reported
 * NOT RUN. Under dp.test.js.forks > 1 fixedPortRelayJsTest and editorJsTest each get the whole
 * bound (#1178); a hung or unrun file in either still fails the build.
 */
val EDITOR_JS_TEST_BOUND_MINUTES = 25L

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
