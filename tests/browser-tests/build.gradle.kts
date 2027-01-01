// module-structure.md §5.12 — allowed internal deps: app (full context, end-to-end), web, js-rendered (test data).
// Its `test` runs in `build`/`check` like every module's (the root `browserTest` runs it alone);
// only `siteShots` below stays outside build/check (#297).
plugins { id("datapipelines.common-conventions") }

val lookReference: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    description = "The assembled look reference page (modules/js-rendered build/reference), for LookReferencePageBrowserTest (#991)."
}

dependencies {
    testImplementation(project(":modules:app"))
    // #721: SiteShotsRailOrderTest pins the screenshot driver's rail table against AppNav.ITEMS.
    testImplementation(project(":modules:web"))
    // #987 (js-rendered F3, A4/A6): the engine's files the page must receive byte for byte (JsRenderedEngineFiles), and
    // Node's emitted inputs and results the page's own draw must equal (the jsRenderedTestData configuration).
    testImplementation(project(":modules:js-rendered"))
    testImplementation(project(path = ":modules:js-rendered", configuration = "jsRenderedTestData"))
    // #1291 Gate 2: test-only rank-7 promotion extension fixture discovered on test classpaths via ServiceLoader.
    testImplementation(project(":modules:promotion-test-family"))
    // #991 (js-rendered F7): the assembled look reference page, a task output of the same module (no new edge);
    // LookReferencePageBrowserTest serves that directory to its own browser (the test task's dp.reference.dir, below).
    lookReference(project(path = ":modules:js-rendered", configuration = "jsRenderedReference"))

    // Seeding the local admin needs a real Argon2id hash of the known password —
    // same declared-exception rationale as tests/integration-tests (§5.11's note).
    testImplementation(libs.argon2.jvm)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.playwright)
    testImplementation(libs.zxing.core)
    // #8 lane 8b: the JavaScript authoring walk uses the native isolate.
    testRuntimeOnly(libs.graalvm.js.isolate.community)
}

// The proxy is one shared test source. The browser module has no dependency on the integration module.
val stageConfigurationProxy by tasks.registering(Sync::class) {
    from(rootProject.file("tests/integration-tests/src/test/kotlin/co/datapipelines/integration/ConfigurationCachingProxy.kt"))
    into(layout.buildDirectory.dir("generated/configuration-proxy"))
}
kotlin.sourceSets.named("test") { kotlin.srcDir(stageConfigurationProxy) }
sourceSets["test"].resources.srcDir(rootProject.file("modules/application/src/test/resources/configuration"))

val configurationJar = project(":modules:app").tasks.named("bootJar").map { it.outputs.files.singleFile }
tasks.named<Test>("test") {
    dependsOn(":modules:app:bootJar")
    inputs.file(configurationJar)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Ddp.bootJar.path=" + configurationJar.get().absolutePath) })
}

// `siteShots` — the marketing site's screenshots, produced by a script (070 §C). Wired the
// way `websiteExport` is (modules/web/build.gradle.kts): a JavaExec over this module's TEST
// runtime classpath, because the driver shares the browser suite's Playwright dependency and
// nothing in production depends on it.
//
// Deliberately NOT part of build/check/browserTest: it drives a RUNNING demo deployment
// (./app.sh --start --demo nyc) and overwrites files under modules/web/.../static/site/img.
// It is invoked explicitly, after a UI round, to make the page catch up with the product.
//
//   ./gradlew siteShots -PshotsUrl=http://localhost:8080 \
//                       -PshotsEmail=you@example.com -PshotsPassword=… \
//                       [-PshotsSet=app|home] [-PshotsTheme=dark] [-PshotsFailingPipeline=<name>] [-PshotsOut=<dir>] \
//                       [-PshotsHeroOut=<dir>] [-PshotsPipeline=<name>] [-PshotsHeroPipeline=<name>] [-PshotsInspectNode=<id>] \
//                       [-PshotsOnly=<name[,name…]>]
tasks.register<JavaExec>("siteShots") {
    group = "documentation"
    description = "Captures the marketing site's screenshots from a running demo deployment (070 §C)."
    dependsOn("testClasses")
    mainClass.set("co.datapipelines.browser.SiteShotsMain")
    classpath = sourceSets["test"].runtimeClasspath
    // The default output directory is repo-relative; a JavaExec's working directory is the
    // SUBPROJECT, so without this the shots land in tests/browser-tests/modules/web/... and
    // the page keeps serving the old ones (measured, 2026-09-04).
    workingDir = rootProject.projectDir
    // Project properties are resolved at configuration time; the driver reads system
    // properties so the same values work from an IDE run configuration.
    doFirst {
        mapOf(
            "dp.shots.url" to "shotsUrl",
            "dp.shots.email" to "shotsEmail",
            "dp.shots.password" to "shotsPassword",
            "dp.shots.out" to "shotsOut",
            "dp.shots.set" to "shotsSet",
            "dp.shots.failingPipeline" to "shotsFailingPipeline",
            // #166: photograph a richer pipeline than the seeded defaults (the graph/inspector
            // shots and the hero respectively); absent = the defaults in SiteShotsMain.
            "dp.shots.pipeline" to "shotsPipeline",
            "dp.shots.heroPipeline" to "shotsHeroPipeline",
            "dp.shots.inspectNode" to "shotsInspectNode",
            // 093 §B: where the hero's poster (2400 wide, device scale 2) and OG (1200x630)
            // copies land. Absent = they are not produced at all — they do not ship with the
            // app and must never be written into static/site/img.
            "dp.shots.heroOut" to "shotsHeroOut",
            // 169: run only the named captures of the `site` set (see the driver's KDoc) —
            // a two-shot round must not overwrite the other PNGs from a different deployment.
            "dp.shots.only" to "shotsOnly",
            // 175: the `home` set's theme — dark|light, default light. Driven through the
            // settings select and restored afterwards; the `site` set is untouched by it.
            "dp.shots.theme" to "shotsTheme",
            // 175: the review captures' directory was documented (-PshotsReview) but never
            // wired — the driver's prop("shots.review") always fell back to build/site-review.
            "dp.shots.review" to "shotsReview",
        ).forEach { (systemProperty, projectProperty) ->
            (project.findProperty(projectProperty) as String?)?.let { systemProperty(systemProperty, it) }
        }
    }
}

// The browser suite was the tail of every full gate (680 s serial on 2026-09-12: 25 classes,
// one JVM) until the gates excluded it (2026-10-09) and CI sharded it (#669, below). Forks split
// the classes across JVMs; each fork boots its own containers, app and
// Chromium (SharedBrowserE2e is per JVM), so the count is dp.test.forks.e2e — the RAM-priced
// knob — not the ordinary dp.test.forks. DEVELOPMENT.md §9.5.
tasks.named<Test>("test") {
    // Allow an explicit browser-specific heap override (-Pdp.test.heap.browser=2g) while preserving
    // gradle.properties / CI's dp.test.heap=1g cap and falling back to 2g when neither is set.
    maxHeapSize =
        providers.gradleProperty("dp.test.heap.browser").orNull
            ?: providers.gradleProperty("dp.test.heap").orNull
            ?: "2g"
    // #991: the look reference page is a declared input, so a changed page reruns the class that checks it.
    inputs.files(lookReference).withPropertyName("lookReference").withPathSensitivity(PathSensitivity.RELATIVE)
    // #1353: private Caddy TLS fixture and operator prepare-mixed distribution for PagesDeliveryBrowserTest
    // (no ProjectDependency edge added to preserve module-structure §5.12 and PregateGuardInventoryTest).
    dependsOn(":modules:pages:installPrepareMixedDist")
    val pagesCaddyDir = rootProject.layout.projectDirectory.dir("deploy/pages/caddy")
    val prepareMixedDistDir = rootProject.layout.projectDirectory.dir("modules/pages/build/install/prepare-mixed")
    val contentStoreInstallSql =
        rootProject.layout.projectDirectory.file("modules/pages-store/src/main/resources/content-store/v1/install.sql")
    inputs.dir(pagesCaddyDir).withPropertyName("pagesCaddyDir").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(contentStoreInstallSql).withPropertyName("contentStoreInstallSql").withPathSensitivity(PathSensitivity.RELATIVE)
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-Ddp.reference.dir=" + lookReference.singleFile.absolutePath,
                "-Ddp.pages.caddyDir=" + pagesCaddyDir.asFile.absolutePath,
                "-Ddp.prepareMixed.dist=" + prepareMixedDistDir.asFile.absolutePath,
                "-Ddp.pages.contentStoreInstallSql=" + contentStoreInstallSql.asFile.absolutePath,
            )
        },
    )
    maxParallelForks =
        project.providers.gradleProperty("dp.test.forks.e2e").orNull?.toIntOrNull()?.coerceAtLeast(1) ?: 1
    // #139: ONE class order for CI and the box — each fork boots its own containers, app and
    // Chromium, so which suites cohabit a JVM must not depend on the filesystem's scan order.
    // Pinned to alphabetical UNLESS the property is passed: a passed
    // -Pjunit.jupiter.testclass.order.default is forwarded by the conventions plugin, and this
    // default then stays out of its way (the round-060 shuffle override keeps winning).
    if (project.providers.gradleProperty("junit.jupiter.testclass.order.default").orNull == null) {
        systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\$ClassName")
    }
    // #834: Spring Framework 7 stops a cached context's lifecycle beans when another class takes over and starts them
    // again on return. SchedulerAdmission.stop() pauses db-scheduler for good (it is the shutdown path), so a re-entered
    // app accepted "Run now" and never ran it. Keep cached apps running, as Framework 6 did.
    systemProperty("spring.test.context.cache.pause", "never")
    // #438 (owner ruling 2026-10-03): the gates run the browser suite with CI's per-action
    // patience. Only a project property reaches here — `-D` and ORG_GRADLE_PROJECT_* env vars
    // lose to the repo's gradle.properties (measured 2026-09-19) — so scripts/gate.sh and
    // scripts/pregate.sh pass `-Pdp.browser.ciPatience=true` and this forwards it to the test
    // JVM BrowserSuite reads. Absent = 30 s, where a plain local run stays impatient.
    project.providers.gradleProperty("dp.browser.ciPatience").orNull?.let {
        systemProperty("dp.browser.ciPatience", it)
    }
}

// #669: CI runs this suite as BrowserShards.BROWSER_SHARDS parallel jobs, one JVM each, every
// leg passing -Pdp.browser.shard=<i>/<n> (buildSrc/src/main/kotlin/BrowserShards.kt has the rule:
// sorted round-robin over the *Test.kt files read from the tree here, at configuration). Absent
// = today's unfiltered task, which is what build/check and every local run use. A shard = a JVM
// = its own containers, app and Chromium (SharedBrowserE2e, BrowserSuite), so a shard boundary
// changes nothing a case observes. A filtered run is red on verifyTestsExecuted by design, so
// the CI leg excludes that guard by name and verifyBrowserShardExecuted replaces it.
val browserTestSources = layout.projectDirectory.dir("src/test/kotlin").asFile
val browserShard = providers.gradleProperty(BrowserShards.PROPERTY).orNull?.let { BrowserShards.parseShard(it) }
val browserForkCount =
    project.providers.gradleProperty("dp.test.forks.e2e").orNull?.toIntOrNull()?.coerceAtLeast(1) ?: 1
if (browserShard != null) {
    val shardClasses =
        BrowserShards.partition(BrowserShards.testClassNames(browserTestSources), browserShard.index, browserShard.count)
    // An empty include list is NO filter — the whole suite would run in this leg.
    require(shardClasses.isNotEmpty()) {
        "-P${BrowserShards.PROPERTY}=${browserShard.index}/${browserShard.count} selects no class from $browserTestSources"
    }
    val shardLabel = "${browserShard.index}/${browserShard.count}"
    tasks.named<Test>("test") {
        filter { shardClasses.forEach { includeTestsMatching(it) } }
        doFirst {
            logger.lifecycle("browser shard $shardLabel: ${shardClasses.size} classes\n  " + shardClasses.joinToString("\n  "))
        }
    }
    // The leg's own zero-loss guard: EXACTLY its classes left a result file — none missing (a class
    // silently dropped), none extra (a class run outside its shard). Finalizes `test` like
    // verifyTestsExecuted does, so it judges a red test task too.
    val shardResults = layout.buildDirectory.dir("test-results/test").get().asFile
    val shardGuard = tasks.register("verifyBrowserShardExecuted") {
        group = "verification"
        description = "Fails unless this browser shard wrote a result file for exactly its classes (#669)."
        outputs.cacheIf { false }
        doLast {
            val expected = shardClasses.map { "TEST-$it.xml" }.toSet()
            val present = shardResults.listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }
                ?.map { it.name }?.toSet().orEmpty()
            val missing = (expected - present).sorted()
            val extra = (present - expected).sorted()
            if (missing.isNotEmpty() || extra.isNotEmpty()) {
                throw GradleException(
                    "browser shard $shardLabel: ${expected.size} classes expected in $shardResults; " +
                        "missing ${missing.size} $missing, outside the shard ${extra.size} $extra",
                )
            }
            logger.lifecycle("browser shard $shardLabel: ${present.size} result files = its ${expected.size} classes")
        }
    }
    tasks.named("test") { finalizedBy(shardGuard) }
} else {
    // One process per fork, and Gradle never rebalances them (BalancedTestForks).
    balanceTestForks(browserForkCount)
}

// #669: the partition's CI-covered guard, in `check` (so the gate job's build, Gate A and a local
// `build` run it; no browser, no JVM fork). Every *Test.kt is in exactly one shard of
// BROWSER_SHARDS, no shard is empty, no source would be mis-sharded (a `class …Test` outside a
// file of its own name runs unsharded and in NO shard), and the list is not vacuous.
val verifyBrowserShardPartition = tasks.register("verifyBrowserShardPartition") {
    group = "verification"
    description = "Fails unless every browser test class is in exactly one of the CI shards (#669)."
    outputs.cacheIf { false }
    doLast {
        val names = BrowserShards.testClassNames(browserTestSources)
        val problems = BrowserShards.unshardableSources(browserTestSources).toMutableList()
        if (names.size < BrowserShards.MIN_CLASSES) {
            problems += "only ${names.size} *Test.kt classes under $browserTestSources (floor ${BrowserShards.MIN_CLASSES})"
        }
        val shards = (1..BrowserShards.BROWSER_SHARDS).map { BrowserShards.partition(names, it, BrowserShards.BROWSER_SHARDS) }
        shards.forEachIndexed { i, shard -> if (shard.isEmpty()) problems += "shard ${i + 1} is empty" }
        val placed = shards.flatten()
        (placed.groupingBy { it }.eachCount().filterValues { it > 1 }.keys).forEach { problems += "$it is in two shards" }
        (names.toSet() - placed.toSet()).forEach { problems += "$it is in no shard" }
        if (problems.isNotEmpty()) {
            throw GradleException("browser shard partition refused:\n  " + problems.joinToString("\n  "))
        }
        logger.lifecycle(
            "browser shard partition: ${names.size} classes in ${shards.size} shards of ${shards.map { it.size }}",
        )
    }
}
tasks.named("check") { dependsOn(verifyBrowserShardPartition) }

// #1367 — these three functions stand in tests/integration-tests/build.gradle.kts as well: a build file cannot share one.

/** The `--tests` patterns that this invocation gives to [task]. Empty means it runs every class its filter admits. */
fun requestedTests(task: Test): List<String> {
    val patterns = mutableListOf<String>()
    for (request in gradle.startParameter.taskRequests) {
        var here = false
        val words = request.args.iterator()
        while (words.hasNext()) {
            val word = words.next()
            when {
                word == "--tests" -> words.next().let { if (here) patterns += it }
                word.startsWith("--tests=") -> if (here) patterns += word.substringAfter('=')
                !word.startsWith("-") -> here = word.removePrefix(":") in setOf(task.path.removePrefix(":"), task.name)
            }
        }
    }
    return patterns
}

/** Whether the test filter's [pattern] names the class [name], in full or by its simple name. */
fun namesClass(
    pattern: String,
    name: String,
): Boolean =
    Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) }).let {
        it.matches(name) || it.matches(name.substringAfterLast('.'))
    }

/** Whether this run of [task] can select a case of the class [name], by the shard's filter and the invocation's `--tests`. */
fun selects(
    task: Test,
    name: String,
): Boolean =
    listOf(task.filter.includePatterns, requestedTests(task)).all { patterns ->
        // What follows the last dot may name a method.
        patterns.isEmpty() || patterns.any { namesClass(it, name) || namesClass(it.substringBeforeLast('.'), name) }
    } && task.filter.excludePatterns.none { namesClass(it, name) }

// #1367 — the releases that ConfigurationRolloutBrowserTest starts, built by the integration module. Only a leg or a filtered
// run that can select that class builds them. The filter is complete only when Gradle draws the task graph.
tasks.named<Test>("test") {
    val rollout = "tests/integration-tests"
    val consumers = "$rollout/src/test/resources/configuration-rollout/releases/consumers.tsv"
    val name = "ConfigurationRolloutBrowserTest"
    val started =
        providers.fileContents(rootProject.layout.projectDirectory.file(consumers)).asText.map { text ->
            text.lines().single { it.startsWith("$name\t") }.substringAfter('\t').split(' ')
        }
    val releases = provider { if (selects(this, "co.datapipelines.browser.$name")) started.get() else emptyList() }
    dependsOn(releases.map { all -> all.map { ":tests:integration-tests:configurationRelease" + it.replaceFirstChar(Char::uppercase) } })
    val built = rootProject.layout.projectDirectory.dir("$rollout/build/configuration-rollout/releases")
    inputs
        .files(releases.map { all -> all.map { built.file("$it/$it.jar") } })
        .withPropertyName("rolloutReleases")
        .withPathSensitivity(PathSensitivity.NONE)
    systemProperty("dp.rollout.releases", built.asFile.absolutePath)
}
