import org.gradle.api.artifacts.dsl.LockMode

// Root build — module-structure.md §7.
// Conventions are applied per-module via the `datapipelines.common-conventions`
// plugin from buildSrc; this file carries only project coordinates and the
// cross-module verification tasks.

plugins {
    base
    // Aggregated coverage report across all modules (module-structure.md §7.7).
    // The plugin is applied per-module by CommonConventionsPlugin; here it only
    // merges every module's measurements into the root `koverHtmlReport` /
    // `koverXmlReport` tasks via the `kover` dependency configuration below.
    // No version: the plugin jar is already on the build-script classpath via
    // buildSrc, so a versioned alias would be rejected as a duplicate.
    id("org.jetbrains.kotlinx.kover")
}

allprojects {
    group = "co.datapipelines"
    version = providers.gradleProperty("datapipelines.version").getOrElse("1.0.0-SNAPSHOT")
}

dependencies {
    // Root Kover aggregate, derived reactively (009/F9 → 012/F3): wire every
    // subproject that ACTUALLY applies the Kover plugin, via
    // pluginManager.withPlugin. The previous `buildFile.exists()` filter
    // dragged :tests:integration-tests (Testcontainers) into the report's
    // task graph — the root koverHtmlReport then needed a Docker daemon, and
    // the aggregate absorbed integration coverage, making its numbers
    // incomparable with the unit-only 2026-08-15 baseline the COVERAGE_FLOORS
    // derive from. :tests:integration-tests is therefore excluded from the
    // ROOT aggregate DELIBERATELY, for baseline comparability; its own
    // module-level report still exists. A future subproject without the
    // Kover plugin is simply not wired — no obscure resolution break.
    // (The callbacks fire as each subproject applies the plugin, which is
    // after this block runs; the root `kover` configuration is not resolved
    // until the report tasks execute, so late additions are safe.)
    subprojects.forEach { sub ->
        sub.pluginManager.withPlugin("org.jetbrains.kotlinx.kover") {
            if (sub.path != ":tests:integration-tests") {
                kover(project(sub.path))
            }
        }
    }
}

// The root project resolves the `kover` aggregation configuration, so it locks
// like every module does (module-structure.md §7.6) — same STRICT mode, same
// regenerate-with-resolveAndLockAll flow (DEVELOPMENT.md §6.2).
dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

// Same "lock all configurations in a single build execution" pattern the
// convention plugin registers per module — the root has no convention plugin,
// so it registers its own copy.
tasks.register("resolveAndLockAll") {
    group = "verification"
    description = "Resolves every resolvable configuration; run with --write-locks to (re)generate gradle.lockfile."
    notCompatibleWithConfigurationCache("Resolves configurations eagerly at execution time")
    doFirst {
        require(gradle.startParameter.isWriteDependencyLocks) {
            "$path must be run with --write-locks; its only purpose is regenerating gradle.lockfile"
        }
    }
    doLast {
        configurations
            .filter { it.isCanBeResolved }
            .forEach { it.resolve() }
    }
}

// ---------------------------------------------------------------------------
// Cold dependency-verification surface (025b/C2 — the CI `cold-verify` job).
//
// Gradle checks gradle/verification-metadata.xml ONLY for artifacts it
// downloads in the current run, so a metadata gap is visible only to a cold
// GRADLE_USER_HOME resolving the configuration that carries the artifact.
// `bootJar` alone resolves just runtime graphs; the T30 gaps were mostly
// test-only and tool-only artifacts. These tasks resolve EVERY resolvable
// configuration of EVERY project — runtimeClasspath, testRuntimeClasspath,
// the compile classpaths, the detekt/ktlint tool classpaths, Kover plumbing —
// so a cold run verifies the whole dependency surface. Same
// isCanBeResolved-guarded pattern as resolveAndLockAll above; a configuration
// a project does not have simply never exists, so there is nothing to fail on.
// ---------------------------------------------------------------------------
val resolveDependencyVerificationSurface = tasks.register("resolveDependencyVerificationSurface") {
    group = "verification"
    description = "Resolves every resolvable configuration in every project; run against a cold GRADLE_USER_HOME to exercise verification-metadata.xml."
}

allprojects {
    val resolveOwnDependencyVerificationSurface = tasks.register("resolveOwnDependencyVerificationSurface") {
        group = "verification"
        description = "Resolves every resolvable configuration of this project (the per-project half of :resolveDependencyVerificationSurface)."
        notCompatibleWithConfigurationCache("Resolves configurations eagerly at execution time")
        doLast {
            configurations
                .filter { it.isCanBeResolved }
                .forEach { it.resolve() }
        }
    }
    resolveDependencyVerificationSurface.configure { dependsOn(resolveOwnDependencyVerificationSurface) }
}

// ---------------------------------------------------------------------------
// §4.2 enforcement — the allowed-dependency table, machine-checked.
//
// "A module's dependencies block MUST list a subset of its row below, and every
//  module it uses at compile time MUST be listed explicitly."
//
// Adding an edge means editing module-structure.md §4.2 FIRST, then this map.
// That ordering is the review gate; this task is what makes it non-optional.
//
// #214: the map is also compared against the §4.2 TABLE ITSELF (parsed from
// docs/module-structure.md) in both directions — a hand copy compared to
// nothing drifts silently, and did (the §4.1 diagram omitted calculators and
// scripting for two rounds). And every module the table names must appear in
// §4.1's diagram block; edge fidelity there stays a human read.
// ---------------------------------------------------------------------------
val allowedInternalDependencies: Map<String, Set<String>> = mapOf(
    ":modules:typesystem" to emptySet(),
    // 072 calculators §0.4/C12 — layer 0 beside typesystem. The empty-but-for-typesystem row IS
    // the purity guarantee: a kind that could reach a database or an HTTP client would stop being
    // a pure function of its inputs, and the executor's freedom to evaluate one anywhere depends
    // on that. Adding a second entry here is the change a reviewer must refuse.
    ":modules:calculators" to setOf(":modules:typesystem"),
    // #1247 (DP Locale implementation record §4) — layer 1: the shipped message packs and, from #1248, the typed display
    // formatting. Its only edge is typesystem, for the supported locale tags and the logical types; a renderer or a
    // settings edge here would tie plain text to one consumer.
    ":modules:locale" to setOf(":modules:typesystem"),
    // #1347 (DP Pages implementation record P1) — layer 0: the theme tokens and the five packaged stylesheets. A leaf: a
    // theme is bytes and tokens, and every module that prints a page sits above it.
    ":modules:styles" to emptySet(),
    // #1347 — layer 2: the packaged FreeMarker catalog, passive HTML and the bounded renderer. `locale` supplies the one
    // deployment presentation that sets lang/dir and formats every value; `typesystem` the logical types.
    ":modules:components" to setOf(":modules:typesystem", ":modules:locale"),
    // 7a script engine — layer 0 beside typesystem. The seam evaluates untrusted script
    // bodies as pure functions of their JSON input (transform-nodes design §4.1); its only
    // internal edge is typesystem, for the canonical LogicalType/ColumnSchema the type gate
    // (§5.3) and the egress encoding rule over. A second entry here would give a script
    // engine a route to I/O that the purity test and the breach suite do not fence.
    ":modules:scripting" to setOf(":modules:typesystem"),
    // #194 (parameter-engine record P17, §2.1) — layer 0 beside typesystem: the generic `Dag<T>`
    // primitive, moved out of `dag` so the parameter engine can build a graph without inheriting
    // the executor's dependency set. Stdlib only; an entry here is a reason to stop and ask why a
    // graph needs it.
    ":modules:graph" to emptySet(),
    // #868 G1 (dependency-graph record §3.1) — layer 0 beside `graph`: the neutral business-object dependency
    // contract (immutable graph types, the provider contract, the family registry, the bounded walk and its
    // fingerprint). Kotlin/JDK only — no Spring, JDBC, auth, pipeline, template, scheduler or renderer — so that
    // datasource/API/schedule identities never get a permanent pipeline-specific home. An entry here is the change
    // a reviewer must refuse; DependencyContractBoundaryTest fences the import side.
    ":modules:dependency-contract" to emptySet(),
    // #1290 P01a — layer 1, TEST-ONLY: synthetic rank-7 promotion extension fixture (module-structure §5.27).
    // Depends ONLY on dependency-contract; every edge INTO it is a `testImplementation` (testOnlyModules below).
    ":modules:promotion-test-family" to setOf(":modules:dependency-contract"),
    // #1284 — layer 0, the pure authorization contracts. Only integration test sources consume the baseline.
    ":modules:authorization" to emptySet(),
    // #985 (js-rendered charts record §5.1, F1) — layer 0: the chart engine, plain JavaScript resources run in
    // Node (its own suite) and in the GraalJS sandbox, plus the one Kotlin object that lists them. No internal edge:
    // the engine is a pure function of its input (record §4.3, R-PURE); an entry here is a reason to stop and ask.
    ":modules:js-rendered" to emptySet(),
    // #756 — layer 0, TEST-ONLY: the shared Logback snapshot capture (module-structure §5.23). Logback only; every
    // edge INTO it is a `testImplementation`, which verifyModuleDependencies enforces (testOnlyModules below).
    ":modules:log-capture" to emptySet(),
    // #266 — layer 0 beside typesystem: the generic batching writer (an ordered, bounded group
    // commit in front of a store). Its main sources use stdlib, coroutines and slf4j only; the stores'
    // sinks live with the modules that own the stores (`auth`, `web`). A production dependency here
    // would teach the primitive about a store, which is the thing it exists not to know.
    ":modules:persistence" to setOf(
        // #756 — test-only: the shared log capture (module-structure §5.23).
        ":modules:log-capture",
    ),
    ":modules:pipeline-contract" to setOf(":modules:typesystem", ":modules:calculators"),
    // #1347 — layer 2: the DP Pages domain, compiler and ports. `dependency-contract` for DeclaredPin on every resolved
    // pin (internal/CompileState.declared); `pipeline-contract` for OrgContext.KEYS, ContextKeys.PLATFORM and the
    // pipeline name grammar. Application → Pages starts with P2.
    ":modules:pages" to setOf(
        ":modules:components",
        ":modules:styles",
        ":modules:typesystem",
        ":modules:locale",
        ":modules:dependency-contract",
        ":modules:pipeline-contract",
    ),
    ":modules:templates" to setOf(":modules:typesystem", ":modules:pipeline-contract", ":modules:scripting"),
    // `persistence` since #336: FailureShape for the lease's cleanup WARNs (module-structure §5.4).
    ":modules:datasources" to setOf(
        ":modules:typesystem",
        ":modules:persistence",
        // #756 — test-only: the shared log capture (module-structure §5.23).
        ":modules:log-capture",
    ),
    ":modules:staging" to setOf(":modules:typesystem"),
    // #266 — the audit log's batching writer (module-structure §5.19); #504b adds `pipeline-contract`
    // for the shared SearchNeedle rule alone, one published object, boundary-tested like the scheduler's.
    ":modules:auth" to setOf(
        ":modules:typesystem",
        ":modules:pipeline-contract",
        ":modules:persistence",
        // #756 — test-only: the shared log capture (module-structure §5.23).
        ":modules:log-capture",
    ),
    // #9 scheduler — the durable occurrence engine (scheduler design revision §6.2). Pipeline-agnostic
    // by construction: `pipeline-contract` is allowed for the published name grammar alone (A2), and
    // the module's own SchedulerBoundaryTest refuses every other pipeline import. No `dag`, `auth`
    // or `application` edge: the executor, the capacity lease and the system principal sit on the
    // adapter's side of the port, in `web`.
    ":modules:scheduler" to setOf(":modules:typesystem", ":modules:pipeline-contract"),
    // #785 dp-lake P2 (design record §3a, call 12) — the managed lake: Iceberg's JdbcCatalog on DP's own
    // Postgres, the lease/fence/revision-log layer, and (later lanes) staging hand-off, definitions,
    // delivery, reads, maintenance and recovery. P2 compiles against typesystem, persistence and
    // pipeline-contract (the §13.25 codes); the other four are the record's set, allowed ahead for
    // P1/P3–P7 and undeclared until used.
    ":modules:lake" to setOf(
        ":modules:typesystem",
        ":modules:persistence",
        ":modules:datasources",
        ":modules:staging",
        ":modules:pipeline-contract",
        ":modules:scheduler",
        ":modules:auth",
        // #756 — test-only: the shared log capture (module-structure §5.23).
        ":modules:log-capture",
    ),
    ":modules:dag" to setOf(
        ":modules:typesystem",
        ":modules:calculators",
        ":modules:pipeline-contract",
        ":modules:templates",
        ":modules:datasources",
        ":modules:staging",
        // 7c (#7) — the SCRIPT node's executor: evaluations run through 7a's pool and the
        // type gate, both scripting. The dag-executor.md layering table moves with this row.
        ":modules:scripting",
        // #194 — `Dag<T>` now lives in `graph` (same package); the executor builds its DAGs from it.
        ":modules:graph",
        // #321 — `FailureShape` only: the stale sweep's and the event retention's failure lines name a
        // store failure by its class and SQLState. `dag` does not sit on the batching writer (§4.2 note).
        ":modules:persistence",
        // #756 — test-only: the shared log capture (module-structure §5.23).
        ":modules:log-capture",
    ),
    // #194 lane B (parameter-engine record §2.2/§2.4) — the parameter engine, layer 4 beside `dag`.
    // `pipeline-contract` is compiled against (TemplateRef, the name grammars, the template/datasource
    // ports the save-time validator calls — record §14 item 3, answered); `templates` and `datasources`
    // are allowed for the selector runtime (lane C) and not declared until something compiles against
    // them. No `dag`: the engine builds its graph from `graph`'s Dag<T> without the executor's set.
    ":modules:parameters" to setOf(
        ":modules:typesystem",
        ":modules:graph",
        ":modules:pipeline-contract",
        ":modules:templates",
        ":modules:datasources",
        // #756 — test-only: the shared log capture (module-structure §5.23).
        ":modules:log-capture",
    ),
    // #10 dashboards (implementation spec §1, record D29) — the two documents (visualizations and
    // dashboards), their readers/validators, repositories, lifecycle and transfer. Layer 5, above
    // `parameters` (the set pin). `templates` is allowed for the pin checks and NOT declared: every
    // template fact arrives through pipeline-contract's ports. No `dag`/`datasources`/`graph`: the
    // runtime (L2) lives in `application`, and the pipeline facts a dashboard needs arrive through a port.
    ":modules:visualization" to setOf(
        ":modules:typesystem",
        ":modules:pipeline-contract",
        ":modules:templates",
        ":modules:parameters",
    ),
    // The cross-aggregate use-case layer (056/R6): below `web` and `mcp-server`, above the
    // domain modules. `templates` and `datasources` are allowed here for slices B/C's moves
    // (the import services, promotion) and are not declared in the module's build file until
    // something compiles against them.
    ":modules:application" to setOf(
        ":modules:pages",
        ":modules:log-capture",
        ":modules:typesystem",
        ":modules:scripting",
        ":modules:pipeline-contract",
        ":modules:templates",
        ":modules:datasources",
        ":modules:dag",
        ":modules:auth",
        // #194 (record §2.4) — promotion and the templates reverse arrow (lane D); allowed ahead, undeclared.
        ":modules:parameters",
        // #10 — DashboardRuntime and the promotion of the two artifacts (L2, L1c); allowed ahead, undeclared.
        ":modules:visualization",
        // #868 G1 (record §3.1) — application/dependencies: the DI-assembled registry's release adapters
        // (DependencySource → provider, snapshot → ReleaseClosure) and the REPEATABLE READ planning walk.
        ":modules:dependency-contract",
        // #868 G1 (record §3.1 [R31; F7]) — the schedule family's provider adapter (G2/#786) reads the scheduler's
        // model; acyclic because `scheduler` depends only on typesystem and pipeline-contract. Allowed ahead, undeclared.
        ":modules:scheduler",
        // #985/#986 (js-rendered record §5.1, §5.3) — the ChartEngine port's implementation loads the engine files as
        // the scripting entry's program (F2, a main edge); the JVM guards run through the same entry.
        ":modules:js-rendered",
        // #1285 (F02a) — pure write admission and settlement contracts and ports.
        ":modules:authorization",
    ),
    ":modules:mcp-server" to setOf(
        ":modules:typesystem",
        ":modules:calculators",
        ":modules:pipeline-contract",
        ":modules:templates",
        ":modules:datasources",
        ":modules:dag",
        ":modules:auth",
        ":modules:application",
        // #194 (record §2.4) — the six parameter-set tools (lane D); allowed ahead, undeclared.
        ":modules:parameters",
        // #10 — the thirteen visualization/dashboard tools (L1b); allowed ahead, undeclared.
        ":modules:visualization",
    ),
    ":modules:web" to setOf(
        ":modules:typesystem",
        ":modules:calculators",
        ":modules:scripting",
        ":modules:pipeline-contract",
        ":modules:templates",
        ":modules:datasources",
        ":modules:staging",
        ":modules:dag",
        ":modules:auth",
        ":modules:application",
        ":modules:mcp-server",
        // #9 — the schedules REST surface and the scheduler's composition root (web/config, A3).
        ":modules:scheduler",
        // #194 (record §2.4) — the parameter-set REST routes and the engine's wiring (lane D); allowed ahead, undeclared.
        ":modules:parameters",
        // #266 — the execution-event record's and the replay log's batching writers, and their metrics.
        ":modules:persistence",
        // #10 — the visualization/dashboard REST routes, the runtime routes and the wiring (L1b/L2); allowed ahead, undeclared.
        ":modules:visualization",
        // #785 — the managed lake's after-Flyway boot check (LakeCatalogStartupCheck, web/config).
        ":modules:lake",
        // #868 G1 — the release wiring assembles the production family registry, the GraphLimits object and the
        // ReleasePlanningDeadline seam (web/release/ReleaseConfiguration).
        ":modules:dependency-contract",
        // #987 (js-rendered F3) — the page loads the chart engine's files from the engine module (ui/JsRenderedAssetConfig).
        ":modules:js-rendered",
        // #1347 — the Pages asset contract (HtmxRuntimeProvider over static/vendor/htmx) and the two refusing authority
        // beans (web/config/PagesAuthorityConfiguration).
        ":modules:pages",
        // #756 — test-only: the shared log capture (module-structure §5.23).
        ":modules:log-capture",
        // #1290 — test-only: synthetic rank-7 promotion extension fixture (module-structure §5.27).
        ":modules:promotion-test-family",
    ),
    // #756 — test-only `log-capture` on both (module-structure §5.23). #1135 r4: `datasources` for the log boundary's
    // identity-statement filter. `typesystem` supplies the supported presentation locale registry at startup.
    // #1353 A2: `components` and `pages` are archive-only inputs for `generatePagesBuildDigest` (never compiled against).
    ":modules:app" to setOf(
        ":modules:web",
        ":modules:datasources",
        ":modules:typesystem",
        ":modules:components",
        ":modules:pages",
        ":modules:log-capture",
    ),
    ":modules:pages-store" to setOf(":modules:pages", ":modules:application"),
    // #1290 — test-only `web`, `auth`, `pipeline-contract` and `dependency-contract` (module-structure §5.11): the extension
    // proof composes the booted application's own promotion planner and receiver, whose constructors name those modules' types.
    ":tests:integration-tests" to setOf(
        ":modules:app", ":modules:web", ":modules:auth", ":modules:pipeline-contract", ":modules:dependency-contract",
        ":modules:log-capture", ":modules:authorization", ":modules:application", ":modules:promotion-test-family",
        // #1347 — test-only `pages` and `locale`: the reservation parity, compiler contexts and production-authority boot.
        // #1350 — test-only `pages-store` distribution input (installDist artifact only, never compiled onto test classpath).
        ":modules:pages", ":modules:locale", ":modules:pages-store",
    ),
    // #987 — test-only `js-rendered` (module-structure §5.12); #1291 Gate 2 — test-only `promotion-test-family`.
    ":tests:browser-tests" to setOf(":modules:app", ":modules:web", ":modules:js-rendered", ":modules:promotion-test-family"),
)

// Kover wires a per-module SELF-edge through its `kover` aggregation bucket —
// plugin plumbing, not a §4.2 declaration. The names below are the exact
// plumbing configurations of the PINNED plugin, probed 2026-08-16
// (org.jetbrains.kotlinx.kover 0.9.9: every module's `kover` configuration
// holds exactly one ProjectDependency — its own self-edge;
// `koverExternalArtifacts` holds none). 009/F7 exempted ANY configuration
// named kover* wholesale; 012/F4 narrows that to these exact names AND to
// SELF-edges only, so that a module declaring `kover(project(":modules:x"))`
// (a documented Kover API the root build itself uses) still fails the guard,
// as does a self-edge declared through a non-plumbing configuration such as
// `implementation(project(":modules:x"))` inside x itself.
val koverPlumbingConfigurations = setOf("kover", "koverExternalArtifacts")

// #214 — the §4.2 table and the §4.1 diagram, parsed out of the doc so the
// normative text and this map cannot drift apart. Map keys are Gradle paths
// (`:modules:templates`); the table names modules plainly (`templates`,
// `tests/integration-tests`).
fun String.toLayeringTableName(): String =
    removePrefix(":").replace(":", "/").removePrefix("modules/")

fun parseLayeringTable(docText: String): Map<String, Set<String>> {
    require(docText.contains("### 4.2 The dependency rule")) {
        "docs/module-structure.md has no '### 4.2 The dependency rule' section"
    }
    val section = docText
        .substringAfter("### 4.2 The dependency rule")
        .substringBefore("### 4.3")
    val rowPattern = Regex("""^\| `([^`]+)` \| (.+) \|$""")
    val table = section.lineSequence()
        .mapNotNull { rowPattern.find(it.trim())?.destructured }
        .associate { (module, depsCell) ->
            module to Regex("""`([^`]+)`""").findAll(depsCell)
                .map { it.groupValues[1] }
                .toSet()
        }
    require(table.isNotEmpty()) {
        "docs/module-structure.md §4.2 yielded no table rows — the parse is broken, not the table"
    }
    return table
}

fun parseLayeringDiagram(docText: String): String {
    require(docText.contains("### 4.1 Layered dependency graph")) {
        "docs/module-structure.md has no '### 4.1 Layered dependency graph' section"
    }
    return docText
        .substringAfter("### 4.1 Layered dependency graph")
        .substringBefore("### 4.2")
        .substringAfter("```")
        .substringBefore("```")
}

val verifyModuleDependencies = tasks.register("verifyModuleDependencies") {
    group = "verification"
    description = "Fails if any module declares a project dependency outside its module-structure.md §4.2 row, if a test-only module is declared outside a test configuration, if the §4.2 table and this build's map disagree, or if a §4.2 module is absent from the §4.1 diagram."

    val moduleStructureDoc = layout.projectDirectory.file("docs/module-structure.md")
    inputs.file(moduleStructureDoc)

    // Snapshot at configuration time: Gradle 9 forbids cross-project state access from task actions.
    // (The registration action itself runs at task realization — after all projects are
    // evaluated — so the subproject configurations are fully populated here.)
    val declared: Map<String, Set<String>> = subprojects
        .filter { it.buildFile.exists() }
        .associate { sub ->
            sub.path to sub.configurations
                .flatMap { cfg ->
                    val isKoverPlumbing = cfg.name in koverPlumbingConfigurations
                    cfg.dependencies.withType(ProjectDependency::class.java)
                        // Only the plugin's OWN self-edges are exempt (012/F4) —
                        // see koverPlumbingConfigurations above for why the
                        // 009/F7 name-prefix blocklist was too wide.
                        .filterNot { isKoverPlumbing && it.path == sub.path }
                        .map { it.path }
                }
                .toSet()
        }
    // #756 — modules that exist for test sources only (module-structure §4.2 note, §5.23). An edge
    // into one from a configuration whose name does not start with `test` would put test tooling
    // on a production classpath. Snapshotted here like `declared`, with the SAME exclusion: only the
    // Kover plugin's own self-edge in its exact plumbing configurations is skipped — a cross-module
    // `kover(project(":modules:log-capture"))` is still a violation.
    val testOnlyModules = setOf(":modules:log-capture", ":modules:promotion-test-family")
    val nonTestEdgesIntoTestOnly: List<String> = subprojects
        .filter { it.buildFile.exists() }
        .flatMap { sub ->
            sub.configurations
                .filterNot { it.name.startsWith("test") }
                .flatMap { cfg ->
                    val isKoverPlumbing = cfg.name in koverPlumbingConfigurations
                    cfg.dependencies.withType(ProjectDependency::class.java)
                        .filterNot { isKoverPlumbing && it.path == sub.path }
                        .filter { it.path in testOnlyModules }
                        .map { dep ->
                            "${sub.path} declares ${dep.path} in its '${cfg.name}' configuration, but ${dep.path} " +
                                "is test-only — declare it with testImplementation (§4.2 note)"
                        }
                }
        }
        .sorted()
    val allowed = allowedInternalDependencies

    // Check the resolved graph too. An otherwise approved direct edge may hide a serving-to-custody path.
    val server = project(":modules:app")
    val operatorPaths =
        listOf("compileClasspath", "runtimeClasspath").associateWith { name ->
            server.configurations.getByName(name).incoming.resolutionResult.allComponents
                .mapNotNull { (it.id as? org.gradle.api.artifacts.component.ProjectComponentIdentifier)?.projectPath }
                .filter { it == ":modules:pages-store" }
        }

    doLast {
        val violations = mutableListOf<String>()
        operatorPaths.forEach { (classpath, forbidden) ->
            forbidden.forEach { violations += ":modules:app $classpath resolves forbidden operator dependency $it" }
        }
        violations += nonTestEdgesIntoTestOnly
        declared.forEach { (modulePath, deps) ->
            val row = allowed[modulePath]
            if (row == null) {
                violations += "$modulePath is not listed in the §4.2 table (add it to the table AND to build.gradle.kts)"
                return@forEach
            }
            (deps - row).sorted().forEach { extra ->
                violations += "$modulePath declares $extra, which is NOT in its §4.2 allowed set $row"
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "module-structure.md §4.2 dependency table violated:\n" +
                    violations.joinToString("\n") { "  - $it" },
            )
        }
        logger.lifecycle("§4.2 dependency table: ${declared.size} modules checked, 0 violations.")

        // #214, part one: the §4.2 table (normative) vs the map above (enforcement).
        val docText = moduleStructureDoc.asFile.readText()
        val table = parseLayeringTable(docText)
        val mapAsTable = allowed.mapKeys { (path, _) -> path.toLayeringTableName() }
            .mapValues { (_, deps) -> deps.map { it.toLayeringTableName() }.toSet() }
        val drift = mutableListOf<String>()
        (table.keys + mapAsTable.keys).toSortedSet().forEach { module ->
            val inTable = table[module]
            val inMap = mapAsTable[module]
            when {
                inTable == null -> drift += "$module is in build.gradle.kts's allowedInternalDependencies but NOT in the §4.2 table"
                inMap == null -> drift += "$module is in the §4.2 table but NOT in build.gradle.kts's allowedInternalDependencies"
                inTable != inMap -> drift += "$module's §4.2 row $inTable disagrees with its map entry $inMap"
            }
        }
        if (drift.isNotEmpty()) {
            throw GradleException(
                "module-structure.md §4.2 table and build.gradle.kts's allowedInternalDependencies disagree " +
                    "(the table is normative; edit it first, then the map):\n" +
                    drift.joinToString("\n") { "  - $it" },
            )
        }

        // #214, part two: every module the table names has its own box in §4.1's
        // diagram. The name must appear between box borders — an occurrence in
        // another module's `←` edge list is an edge, not presence. Edge fidelity
        // stays a human read — ASCII arrows cannot be parsed honestly; module
        // presence can.
        val diagram = parseLayeringDiagram(docText)
        val absent = table.keys.filter { name ->
            !diagram.contains(Regex("""│\s*${Regex.escape(name)}\s*│"""))
        }
        if (absent.isNotEmpty()) {
            throw GradleException(
                "module-structure.md §4.1's diagram does not name these §4.2 modules " +
                    "(the diagram is a rendering of the table; redraw it):\n" +
                    absent.joinToString("\n") { "  - $it" },
            )
        }
        logger.lifecycle("§4.2 table ↔ map ↔ §4.1 diagram: ${table.size} modules consistent.")
    }
}

// #214 — DEVELOPMENT.md §6.3 owns the rationale for hand-verified
// verification-metadata components, because `--write-verification-metadata`
// rewrites the XML and drops hand comments from it. This check fails when the
// XML contains a comment at all (its home is §6.3) and when a component the
// §6.3 table lists is absent from the XML.
val verifyVerificationMetadataDocs = tasks.register("verifyVerificationMetadataDocs") {
    group = "verification"
    description = "Fails when verification-metadata.xml carries a hand comment, or a DEVELOPMENT.md §6.3 hand-verified component is absent from it."

    val metadata = layout.projectDirectory.file("gradle/verification-metadata.xml")
    val developmentDoc = layout.projectDirectory.file("DEVELOPMENT.md")
    inputs.file(metadata)
    inputs.file(developmentDoc)

    doLast {
        val xml = metadata.asFile.readText()
        if (xml.contains("<!--")) {
            throw GradleException(
                "gradle/verification-metadata.xml contains a hand-written XML comment; " +
                    "the checksum regeneration drops comments. The rationale's home is " +
                    "DEVELOPMENT.md §6.3 (Hand-verified entries) — move it there.",
            )
        }
        val docText = developmentDoc.asFile.readText()
        require(docText.contains("#### Hand-verified entries")) {
            "DEVELOPMENT.md §6.3 has no 'Hand-verified entries' table — the home of every hand-verified checksum's rationale"
        }
        val section = docText
            .substringAfter("#### Hand-verified entries")
            .substringBefore("\n---")
        val componentPattern = Regex("""^\| `([^`]+:[^`]+:[^`]+)` \|""")
        val components = section.lineSequence()
            .mapNotNull { componentPattern.find(it.trim())?.groupValues?.get(1) }
            .toList()
        val missing = components.filter { coordinate ->
            val (group, name, version) = coordinate.split(":")
            !xml.contains("""<component group="$group" name="$name" version="$version"""")
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "DEVELOPMENT.md §6.3 lists hand-verified components absent from gradle/verification-metadata.xml:\n" +
                    missing.joinToString("\n") { "  - $it" },
            )
        }
        logger.lifecycle("verification-metadata.xml: comment-free; ${components.size} hand-verified component(s) present.")
    }
}

// T119 (075): the compose env-contract audit runs on every `build`, not when someone
// remembers. It was born in 051 as a hand-run script, and 074 then shipped three
// application.yml keys with no compose pass-through — the exact class it detects — and
// nothing said so for a round. Since 081 it also proves the ONE-AUTHORITY rule over the
// two tracked env files: every variable the app binds is declared in exactly one of
// deploy/env/defaults.env and deploy/secrets.env.example (and the posture-dependent pair
// in neither, because their default is the profile's).
//
// Inputs are declared so an unchanged tree skips it; the gate's `--rerun-tasks` forces
// it regardless, and `> Task :composeEnvAudit UP-TO-DATE` in a log is the tell that a
// run you are citing did not actually execute (MISTAKES.md, the lint variant).
val composeEnvAudit = tasks.register<Exec>("composeEnvAudit") {
    group = "verification"
    description = "Fails if compose.yml, defaults.env or secrets.env.example drift from application.yml's env contract."
    val script = layout.projectDirectory.file("scripts/compose-env-audit.sh")
    inputs.file(script)
    inputs.file(layout.projectDirectory.file("modules/app/src/main/resources/application.yml"))
    inputs.files(layout.projectDirectory.dir("deploy").asFileTree.matching { include("compose*.yml") })
    inputs.file(layout.projectDirectory.file("deploy/env/defaults.env"))
    inputs.file(layout.projectDirectory.file("deploy/secrets.env.example"))
    outputs.file(layout.buildDirectory.file("compose-env-audit.ok"))
    val stamp = layout.buildDirectory.file("compose-env-audit.ok")
    commandLine("bash", script.asFile.absolutePath)
    doLast {
        stamp.get().asFile.apply { parentFile.mkdirs() }.writeText("ok\n")
    }
}

// #196: no secret's VALUE is interpolated into any service's command, entrypoint or
// healthcheck across deploy/compose*.yml — a `${VAR}` there lands on the container's argv,
// which `docker inspect` and `ps` show; `$$VAR` (a name for the shell) and the environment
// are the two allowed homes (deployment.md §4.2.1, §9). Born red on the pre-#196 tree.
val composeArgvSecretsAudit = tasks.register<Exec>("composeArgvSecretsAudit") {
    group = "verification"
    description = "Fails if a compose service's command, entrypoint or healthcheck interpolates a secret's value."
    val script = layout.projectDirectory.file("scripts/compose-argv-secrets-audit.sh")
    inputs.file(script)
    inputs.files(layout.projectDirectory.dir("deploy").asFileTree.matching { include("compose*.yml") })
    outputs.file(layout.buildDirectory.file("compose-argv-secrets-audit.ok"))
    val stamp = layout.buildDirectory.file("compose-argv-secrets-audit.ok")
    commandLine("bash", script.asFile.absolutePath)
    doLast {
        stamp.get().asFile.apply { parentFile.mkdirs() }.writeText("ok\n")
    }
}

// Every `build` runs the layering check and the two compose audits.
subprojects {
    plugins.withId("java") {
        tasks.named("check").configure {
            dependsOn(verifyModuleDependencies, verifyVerificationMetadataDocs, composeEnvAudit, composeArgvSecretsAudit)
        }
    }
}

// Lifecycle aggregates documented in DEVELOPMENT.md §9 and §13.
tasks.register("integrationTest") {
    group = "verification"
    description = "Runs cross-module integration tests (tests/integration-tests)."
    dependsOn(":tests:integration-tests:test")
}

// The browser suite (module-structure §5.12) is :tests:browser-tests:test, so a local `build` and
// `check` RUN it like every module's `test` (#297). scripts/gate.sh and CI's gate job exclude it
// (still compiling its classes); CI's `browser` job runs it in shards (#669, DEVELOPMENT.md §9.0).
// `browserTest` below is the name for running that suite ALONE.
// It downloads browser binaries on first use (Playwright's cache) and launches chromium.
// The screenshot driver is NOT part of build/check: `siteShots` needs a running demo deployment,
// is registered in the module itself (tests/browser-tests/build.gradle.kts) and reachable from
// the root as :tests:browser-tests:siteShots.
tasks.register("siteShots") {
    group = "documentation"
    description = "Captures the marketing site screenshots from a running demo deployment (070 §C)."
    dependsOn(":tests:browser-tests:siteShots")
}

tasks.register("browserTest") {
    group = "verification"
    description = "Runs the Playwright browser suite of the UI golden paths (tests/browser-tests)."
    dependsOn(":tests:browser-tests:test")
}

tasks.register("verify") {
    group = "verification"
    description = "lint + test + build — the pre-push gate (DEVELOPMENT.md §13)."
    dependsOn(
        tasks.named("build"),
        verifyModuleDependencies,
        verifyVerificationMetadataDocs,
        composeEnvAudit,
        composeArgvSecretsAudit,
    )
}
