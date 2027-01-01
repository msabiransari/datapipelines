import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

// module-structure.md §5.11 — test-only edges: app (full context), log-capture, authorization (System inventory), and the
// modules whose types a contract suite composes directly.
import java.time.Duration

plugins { id("datapipelines.common-conventions") }

val pagesStoreDist by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

val pagesPrepareMixedDist =
    configurations.create("pagesPrepareMixedDist") {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }

val pagesHelmSourceSet =
    sourceSets.create("pagesHelm") {
        java.srcDir("src/pagesHelm/kotlin")
        resources.srcDir("src/test/resources")
        compileClasspath += sourceSets["main"].output + sourceSets["test"].output
        runtimeClasspath += output + compileClasspath
    }

configurations.named(pagesHelmSourceSet.implementationConfigurationName) {
    extendsFrom(configurations["testImplementation"])
}
configurations.named(pagesHelmSourceSet.runtimeOnlyConfigurationName) {
    extendsFrom(configurations["testRuntimeOnly"])
}

val pagesStoreHelmSourceSet =
    sourceSets.create("pagesStoreHelm") {
        java.srcDir("src/pagesStoreHelm/kotlin")
        resources.srcDir("src/test/resources")
        compileClasspath += sourceSets["main"].output + sourceSets["test"].output
        runtimeClasspath += output + compileClasspath
    }

configurations.named(pagesStoreHelmSourceSet.implementationConfigurationName) {
    extendsFrom(configurations["testImplementation"])
}
configurations.named(pagesStoreHelmSourceSet.runtimeOnlyConfigurationName) {
    extendsFrom(configurations["testRuntimeOnly"])
}

// #1360 exercises the shared settings catalog through its typed application port.
sourceSets["test"].resources.srcDir(rootProject.layout.projectDirectory.dir("modules/application/src/test/resources/configuration"))

dependencies {
    pagesStoreDist(project(path = ":modules:pages-store", configuration = "pagesStoreDistribution"))
    pagesPrepareMixedDist(project(path = ":modules:pages", configuration = "pagesPrepareMixedDist"))
    testImplementation(project(":modules:app"))
    // #756 — the shared snapshot log capture (module-structure §5.23); test-only, testImplementation alone.
    testImplementation(project(":modules:log-capture"))
    testImplementation(project(":modules:authorization"))
    // #1285 (F02a) — isolated write admission and settlement contract tests over application types.
    testImplementation(project(":modules:application"))
    // #1290 (P01a) — test-only rank-7 promotion extension fixture (module-structure §5.27); testImplementation alone.
    testImplementation(project(":modules:promotion-test-family"))
    // #1290 (P01a) — the same proof composes the booted application's own promotion planner and receiver with that family:
    // `web` holds them, and their constructors name the other three modules' types (module-structure §5.11).
    testImplementation(project(":modules:web"))
    testImplementation(project(":modules:auth"))
    testImplementation(project(":modules:pipeline-contract"))
    testImplementation(project(":modules:dependency-contract"))
    // #1347 — test-only: the Pages reservation parity, compiler contexts and production-authority boot; `locale` for
    // the isolated presentation the Pages suites compare against.
    testImplementation(project(":modules:pages"))
    testImplementation(project(":modules:locale"))

    // The tracer-bullet E2E seeds API keys via SQL, and the stored hash must be a real
    // Argon2id of the full key (auth.md §7.2). The P7 brief asked for auth's
    // `Argon2SecretHasher` used as a plain class — but module-structure §4.2 allows
    // integration-tests ONLY `:modules:app`, and `verifyModuleDependencies` enforces
    // that mechanically, so the hash is computed with the same pinned library and the
    // same parameters (2 / 19 456 / 1, see SecretHasher.kt) instead. Reported to the
    // orchestrator. argon2-jvm's encoded hash is self-describing, so auth's bounded
    // bean verifies it unchanged; no literal hash enters a fixture (HIGH-2).
    testImplementation(libs.argon2.jvm)

    testImplementation(libs.spring.boot.starter.test)
    // #750: housekeeping fixtures share the real metadata transaction. These compile-time
    // JDBC/transaction types already arrive at runtime through app, as in app's own build.
    testImplementation(libs.spring.boot.starter.jdbc)
    // #834: Boot 4's embedded-server context types (the booted application's port) live in their own
    // module, which app keeps as an implementation detail.
    testImplementation(libs.spring.boot.web.server)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    // One container module per supported dialect that needs a real server.
    // DuckDB, SQLite and H2 are embedded (no container). There is no DB2 module —
    // DB2 is not a supported dialect (type-system.md §5 / datasources.md §4.1).
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.mysql)
    testImplementation(libs.testcontainers.mssqlserver)
    testImplementation(libs.testcontainers.oracle.xe)
    // The 089 §F MinIO suite's bucket/upload client (bucket create + PUTs of the
    // generated parquet and the checked-in Iceberg fixture). Test-scoped; the
    // url-connection client keeps Netty off the classpath (see the toml note).
    testImplementation(libs.awssdk.s3)
    testImplementation(libs.awssdk.url.connection.client)
    testImplementation(libs.rest.assured)
    // 137: the mail E2E reads the GreenMail box over IMAP with Jakarta Mail. `app` exposes
    // nothing as `api`, so the starter (the same BOM-managed artifact `auth` sends with) is
    // declared here explicitly — the jackson precedent below.
    testImplementation(libs.spring.boot.starter.mail)
    // The SSE stream's `data:` payloads are parsed as JSON; app exposes its own
    // dependencies as `implementation`, so jackson is declared explicitly here (same
    // catalog alias app's tests already use).
    testImplementation(libs.jackson.module.kotlin)
    // Konsist cross-module architecture guards (module-structure.md §7.8): they scan
    // every module's sources, so they live in the cross-module test suite.
    testImplementation(libs.konsist)

    // The 089 §F four-engine E2E registers a MYSQL datasource and the app resolves the
    // Connector/J driver BY NAME at pool build. The driver is flag-gated (-Pmysql) out of
    // the production runtime (datasources §10.2), so the test JVM adds it to the test
    // runtime explicitly — the same declared exception modules/datasources makes for its
    // own per-dialect container suites, and likewise excluded from lock state below.
    testRuntimeOnly(libs.mysql.connector.j)
    // #8 lane 8b: exercise JavaScript through the real pool and native isolate.
    testRuntimeOnly(libs.graalvm.js.isolate.community)
}

// mysql-connector-j is on this module's test runtime WITHOUT the -Pmysql flag (see the
// dependency's note above), and the ONE committed gradle.lockfile must validate both flag
// states — modules/datasources' ignoredDependencies block is the authority for the pattern.
dependencyLocking {
    ignoredDependencies.add("com.mysql:mysql-connector-j")
}

// #934: bound retained full application contexts in every test task, including security
// assurance. Both 32 and eight cached contexts exceeded the unchanged 4096 MiB staging
// budget in cold CI. Retain only the current cached application: H2 measures the whole
// JVM, including otherwise idle apps. Explicit multi-instance fixtures still own theirs.
tasks.withType<Test>().configureEach {
    systemProperty("spring.test.context.cache.maxSize", "1")
    systemProperty("junit.jupiter.extensions.autodetection.enabled", "true")
}

val e2eForks = providers.gradleProperty("dp.test.forks.e2e").orNull?.toIntOrNull()?.coerceAtLeast(1) ?: 1
val integrationTestSources = layout.projectDirectory.dir("src/test/kotlin").asFile
val rolloutOverlays = layout.projectDirectory.dir("src/test/resources/configuration-rollout/releases")
/** The releases that each rollout class starts. A class that is not named here starts none. */
val rolloutConsumers =
    rolloutOverlays
        .file("consumers.tsv")
        .asFile
        .readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { line -> line.split('\t').let { (name, releases) -> "co.datapipelines.integration.$name" to releases.split(' ') } }
        .filterKeys { !it.endsWith("BrowserTest") }

// Staged release builds configure this project too. Only CI selection and its guard need timing data.
val ciEstimates by lazy {
    IntegrationShards.Estimates(BalancedTestForks.parseSeconds(file("ci-shard-seconds.txt").readText()), rolloutConsumers)
}
val integrationShard =
    providers.gradleProperty(IntegrationShards.PROPERTY).orNull?.let { IntegrationShards.parseShard(it) }
val shardClasses: List<String>? =
    integrationShard?.let { shard ->
        IntegrationShards.partition(integrationTestSources, shard.index, shard.count, ciEstimates).also { selected ->
            require(selected.isNotEmpty()) {
                "-P${IntegrationShards.PROPERTY}=${shard.index}/${shard.count} selects no class from $integrationTestSources"
            }
        }
    }
// Keep shared contexts on one worker in CI. Local runs still honor dp.test.forks.e2e.
val effectiveE2eForks = if (integrationShard != null) 1 else e2eForks
// #1259 / #1308: keep shared-context groups contiguous within one worker JVM and one 64-class batch across all fork counts.
balanceIntegrationTestForks(effectiveE2eForks, forkEvery = 64, selectedClasses = shardClasses)

// 025 B4: the jar smoke (JarSmokeE2eTest) boots the REAL bootJar — the packaged
// classpath, not exploded classes. The task dependency guarantees the jar exists and is
// current whenever the suite runs; the test itself fails with build instructions if the
// file is missing (never silently skips — a guard that can skip is not a guard).
tasks.named<Test>("test") {
    dependsOn(":modules:app:bootJar", ":modules:web:websiteExport", ":modules:mcp-server:docsExport")
    val website = rootProject.layout.projectDirectory.dir("modules/web/build/website-export")
    val websiteReference = website.file("docs/configuration.md")
    val skillReference = rootProject.layout.buildDirectory.file("skill-docs/core-configuration.md")
    inputs.files(websiteReference, website.file("docs/configuration/index.html"), website.file("llms-full.txt"), skillReference)
    systemProperty("dp.configuration.websiteReference", websiteReference.asFile.absolutePath)
    systemProperty("dp.configuration.skillReference", skillReference.get().asFile.absolutePath)
    // CI runs one forked JVM at a time. After #934, Spring's TestContext cache
    // retains at most one entry per test JVM; eviction closes cached contexts and
    // their resources. Manually booted contexts remain their callers' responsibility.
    // The default heap (a quarter of the host's RAM — 4 GB on a 16 GB box) ran OUT in
    // the full-module run: java.lang.OutOfMemoryError booting the alphabetically-late
    // suites, reproduced twice on 2026-09-08 once 089 §F added three more context-booting
    // suites (the MinIO suite and the two-context lake registry suite). A ceiling, not an
    // allocation — the JVM takes only what the cache actually needs.
    maxHeapSize = "6g"
    // The staging budget reads the JVM's live heap (staging.md §8.2: `System.gc()`, then
    // used heap, compared with `max-memory-mb`) — in production one application's heap, in
    // this JVM every retained application's heap. At the shipped 1024 MB the 32nd suite in
    // alphabetical order (CI's single fork: dp.test.forks.e2e=1) measured 1 111 595 KB live
    // before its first two-row stage and got `pipeline.staging.memory_limit_exceeded`
    // (run 35263013651 on d3c5d811; reproduced locally with the class order pinned, 154/#137).
    // Two forks halve the retained contexts, which is why the dev-box gate never saw it. The
    // budget is sized to this JVM through the operator's own key (configuration.md §3.3):
    // two-thirds of the heap above, so a runaway stage still trips the guard well before the
    // JVM's ceiling, while retained contexts are not mistaken for one. #934 bounds the
    // context cache instead of raising this staging threshold again. The jar smoke's child JVM
    // inherits it and stages nothing.
    environment("DATAPIPELINES_STAGING_H2_MAX_MEMORY_MB", "4096")
    // Forks are containers AND contexts: each fork boots its own Postgres/Redis/MySQL set and
    // its own Spring contexts (SharedE2e is per JVM). Sized by dp.test.forks.e2e for unsharded
    // runs and pinned to 1 on sharded runs (#1308) — DEVELOPMENT.md §9.5 has the RAM arithmetic.
    maxParallelForks = effectiveE2eForks
    // #934 recurred with a one-entry context cache. Recycle each test worker after 64 classes
    // to bound the number of suites sharing its heap, while preserving the staging budget.
    forkEvery = 64
    // #139: pin the class order within each worker to alphabetical unless the property is passed.
    // These suites share containers and Spring contexts per worker. A passed
    // -Pjunit.jupiter.testclass.order.default is forwarded by the conventions plugin, and this
    // default then stays out of its way (the round-060 shuffle override keeps winning).
    if (project.providers.gradleProperty("junit.jupiter.testclass.order.default").orNull == null) {
        systemProperty("junit.jupiter.testclass.order.default", "co.datapipelines.integration.SharedContextClassOrderer")
    }
    // The #143/#130 load harness (ExecutionStreamCancelLoadE2eTest) counts its cancel-under-load
    // trials through this knob. Gradle properties, not -D: a -D stops at the build JVM and would
    // silently never reach the test (the shared conventions' own warning). A Gradle property is a
    // tracked input, so a changed trial count invalidates the task instead of riding a cached run.
    providers.gradleProperty("sse157.trials").orNull?.let { systemProperty("sse157.trials", it) }
    // #1290 (P01a): pass the built bootJar path so PromotionFamilyExtensionIntegrationTest verifies test-module exclusion
    // without walking up to the repository root.
    systemProperty("dp.bootJar.path", rootProject.layout.projectDirectory.file("modules/app/build/libs/datapipelines-app.jar").asFile.absolutePath)
    inputs.files(pagesStoreDist, pagesPrepareMixedDist)
    doFirst {
        systemProperty("dp.pagesStore.distDir", pagesStoreDist.singleFile.absolutePath)
        systemProperty("dp.prepareMixed.dist", pagesPrepareMixedDist.singleFile.absolutePath)
    }
}

// #1350: dedicated live-cluster Helm verification task (compiled by check, never executed by check/koverXmlReport).
tasks.register<Test>("pagesStoreHelmTest") {
    group = "verification"
    description = "Live Kind/Helm rehearsal for DP Pages WAL custodian restart, own-Pod RBAC, and enroll (#1350)."
    testClassesDirs = pagesStoreHelmSourceSet.output.classesDirs
    classpath = pagesStoreHelmSourceSet.runtimeClasspath
    outputs.upToDateWhen { false }
    inputs.files(pagesStoreDist)
    doFirst {
        systemProperty("dp.pagesStore.distDir", pagesStoreDist.singleFile.absolutePath)
    }
}

// #1353: dedicated Helm verification task invoked by scripts/helm-check.sh in its packaged-renderer leg.
tasks.register<Test>("pagesHelmTest") {
    group = "verification"
    description = "Rendered Helm release verification for DP Pages mixed delivery and fleet admission (#1353)."
    dependsOn(":modules:app:bootJar")
    testClassesDirs = pagesHelmSourceSet.output.classesDirs
    classpath = pagesHelmSourceSet.runtimeClasspath
    outputs.upToDateWhen { false }
    maxHeapSize = "1g"
    maxParallelForks = 1
    timeout.set(Duration.ofMinutes(5))
    val pagesCaddyDir = rootProject.layout.projectDirectory.dir("deploy/pages/caddy")
    val helmRenderProp = providers.gradleProperty("dp.pages.helmRender")
    val pagesHelmResultsDir = layout.buildDirectory.dir("test-results/pagesHelmTest")
    val pagesHelmStampFile = layout.buildDirectory.file("tmp/pagesHelmTest/run.stamp")
    val requiredPagesHelmCases =
        listOf(
            "rendered Helm release projects mixed ingress ConfigMap, Downward podIP, handoff secret, and app-port probes()",
            "packaged prepare-mixed --verify-fleet enforces all four replacement cases including P2 valid-pair history on rendered Helm(Path)",
            "packaged prepare-mixed --verify checks rendered Helm ConfigMap against staged ingress and refuses drift(Path)",
            "rendered Helm listener mapping with podIP enforces distinct non-loopback peers and edge-peer verify on live connector(Path)",
        )
    inputs.files(pagesPrepareMixedDist)
    inputs.dir(pagesCaddyDir).withPropertyName("pagesCaddyDir").withPathSensitivity(PathSensitivity.RELATIVE)
    helmRenderProp.orNull?.let { systemProperty("dp.pages.helmRender", it) }
    systemProperty("dp.pages.caddyDir", pagesCaddyDir.asFile.absolutePath)
    systemProperty("dp.bootJar.path", rootProject.layout.projectDirectory.file("modules/app/build/libs/datapipelines-app.jar").asFile.absolutePath)
    doFirst {
        val renderRaw = helmRenderProp.orNull?.takeIf { it.isNotBlank() }
            ?: throw GradleException("pagesHelmTest requires -Pdp.pages.helmRender pointing to an existing regular file")
        val renderFile = file(renderRaw)
        if (!renderFile.isFile) {
            throw GradleException("pagesHelmTest -Pdp.pages.helmRender is not an existing regular file: $renderFile")
        }
        systemProperty("dp.prepareMixed.dist", pagesPrepareMixedDist.singleFile.absolutePath)
        val resultsDir = pagesHelmResultsDir.get().asFile
        resultsDir.listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }?.forEach { it.delete() }
        val stamp = pagesHelmStampFile.get().asFile
        stamp.parentFile.mkdirs()
        stamp.writeText("start\n")
        Thread.sleep(20)
    }
    doLast {
        val suiteXml = pagesHelmResultsDir.get().asFile.resolve("TEST-co.datapipelines.integration.PagesHelmDeliveryTest.xml")
        val stamp = pagesHelmStampFile.get().asFile
        if (!suiteXml.isFile) {
            throw GradleException("pagesHelmTest missing required JUnit XML report: $suiteXml")
        }
        if (suiteXml.lastModified() <= stamp.lastModified()) {
            throw GradleException("pagesHelmTest XML report is stale (not freshly written): $suiteXml")
        }
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(suiteXml)
        val rootEl = doc.documentElement
        val tests = rootEl.getAttribute("tests").toIntOrNull() ?: 0
        val failures = rootEl.getAttribute("failures").toIntOrNull() ?: 0
        val errors = rootEl.getAttribute("errors").toIntOrNull() ?: 0
        val skipped = rootEl.getAttribute("skipped").toIntOrNull() ?: 0
        val nodes = rootEl.getElementsByTagName("testcase")
        if (tests <= 0 || nodes.length == 0 || tests != nodes.length) {
            throw GradleException("pagesHelmTest XML report is empty or inconsistent (tests=$tests, testcases=${nodes.length})")
        }
        if (failures != 0 || errors != 0 || skipped != 0) {
            throw GradleException("pagesHelmTest XML report has failures=$failures errors=$errors skipped=$skipped")
        }
        val executed = linkedSetOf<String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as org.w3c.dom.Element
            val name = el.getAttribute("name")
            if (el.getElementsByTagName("failure").length > 0 ||
                el.getElementsByTagName("error").length > 0 ||
                el.getElementsByTagName("skipped").length > 0
            ) {
                throw GradleException("pagesHelmTest testcase did not pass cleanly: $name")
            }
            executed += name
        }
        val missing = requiredPagesHelmCases.filterNot { it in executed }
        if (missing.isNotEmpty()) {
            throw GradleException("pagesHelmTest missing required testcase(s): $missing (executed=$executed)")
        }
    }
}

kover {
    currentProject {
        instrumentation {
            disabledForTestTasks.add("pagesStoreHelmTest")
            disabledForTestTasks.add("pagesHelmTest")
        }
    }
}

tasks.named("check") {
    dependsOn(tasks.named(pagesStoreHelmSourceSet.classesTaskName))
    dependsOn(tasks.named(pagesHelmSourceSet.classesTaskName))
}

// #345 — the gate's security-assurance classes run in THEIR OWN task, never as a filtered
// re-run of `test`. The old stage (`test --rerun --tests <four classes>`) pointed the same
// task at the same `build/test-results/test/` directory the cycle had just filled, and
// Gradle replaced the cycle's ~500 result files with the four classes' — so on a118efde
// (2026-09-30) a cycle with a REAL integration failure recounted `failures=0` over five
// XML files. This task writes `build/test-results/securityAssuranceTest/` instead: the
// cycle's results stay the cycle's, and every post-gate recount (test-recount.sh globs
// every test-results directory) sees both. The heap, the staging budget and the bootJar
// guarantee mirror `test` — these are the same suites in the same shared-container JVM
// (SharedE2e is per JVM); one fork, because the stage runs the four classes alone and the
// class order is the module's pinned one. The class list lives here (the task's inputs);
// gate.sh names the same four when it reads the verdict, and a drifted list fails the
// gate loudly — the verdict treats a missing result file as a failure.
tasks.register<Test>("securityAssuranceTest") {
    group = "verification"
    description =
        "The gate's security-assurance stage: the four security-critical E2E classes, " +
            "always forced, into build/test-results/securityAssuranceTest (#345 — never into test/)."
    val testSourceSet = sourceSets.named("test").get()
    testClassesDirs = testSourceSet.output.classesDirs
    classpath = testSourceSet.runtimeClasspath
    dependsOn(":modules:app:bootJar")
    include(
        listOf(
            "co.datapipelines.integration.EntryInventoryE2eTest",
            "co.datapipelines.integration.PublicContractE2eTest",
            "co.datapipelines.integration.PermissionSeamE2eTest",
            "co.datapipelines.integration.PackagedResolverTest",
        ).map { it.replace('.', '/') + ".class" },
    )
    // The stage's `--rerun` semantics, moved into the task: the verdict is always about
    // this tree, never an UP-TO-DATE echo of an earlier run.
    outputs.upToDateWhen { false }
    maxHeapSize = "6g"
    environment("DATAPIPELINES_STAGING_H2_MAX_MEMORY_MB", "4096")
    // Keep CI / serial pregate at 1 fork while letting workstation runs execute the four
    // independent classes concurrently instead of evicting the 1-entry TestContext cache 3 times.
    maxParallelForks =
        minOf(4, project.providers.gradleProperty("dp.test.forks.e2e").orNull?.toIntOrNull()?.coerceAtLeast(1) ?: 1)
    if (project.providers.gradleProperty("junit.jupiter.testclass.order.default").orNull == null) {
        systemProperty("junit.jupiter.testclass.order.default", "co.datapipelines.integration.SharedContextClassOrderer")
    }
    inputs.files(pagesStoreDist, pagesPrepareMixedDist)
    doFirst {
        systemProperty("dp.pagesStore.distDir", pagesStoreDist.singleFile.absolutePath)
        systemProperty("dp.prepareMixed.dist", pagesPrepareMixedDist.singleFile.absolutePath)
    }
}

// #1308: sharded integration runs write atomic incremental JUnit XML checkpoints outside
// build/test-results/ so a timeout preserves completed cases without double-counting local runs,
// and finalize `test` with verifyIntegrationShardExecuted (replacing verifyTestsExecuted).
if (integrationShard != null && shardClasses != null) {
    val shardLabel = "${integrationShard.index}/${integrationShard.count}"
    val checkpointDir = layout.buildDirectory.dir("integration-shard-checkpoints")
    tasks.named<Test>("test") {
        IntegrationShards.attachIncrementalXml(this, checkpointDir)
        doFirst {
            logger.lifecycle(
                "integration shard $shardLabel: maxParallelForks=$effectiveE2eForks " +
                    "(requested dp.test.forks.e2e=$e2eForks), ${shardClasses.size} classes\n  " +
                    shardClasses.joinToString("\n  "),
            )
        }
    }
    val shardResults = layout.buildDirectory.dir("test-results/test")
    val verifyIntegrationShardExecuted =
        tasks.register("verifyIntegrationShardExecuted") {
            group = "verification"
            description = "Fails unless this integration shard wrote canonical XML for exactly its classes (#1308)."
            outputs.cacheIf { false }
            doLast {
                IntegrationShards.verifyShardExecuted(shardLabel, shardClasses, shardResults.get().asFile)
                logger.lifecycle(
                    "integration shard $shardLabel: ${shardClasses.size} result files = its ${shardClasses.size} classes",
                )
            }
        }
    tasks.named("test") { finalizedBy(verifyIntegrationShardExecuted) }
}

// #1308: source-only partition guard (no dependsOn("testClasses") so gate's --offline Kover step stays fast)
// and publisher self-test wired into `check`.
val verifyIntegrationShardPartition =
    tasks.register("verifyIntegrationShardPartition") {
        group = "verification"
        description = "Fails unless every integration test class and shared-context group is cleanly partitioned (#1308)."
        outputs.cacheIf { false }
        doLast {
            val names = BrowserShards.testClassNames(integrationTestSources)
            val shards = IntegrationShards.verifyPartition(integrationTestSources, estimates = ciEstimates)
            integrationShard?.let { check(shardClasses == shards[it.index - 1]) { "Live selection differs from verified partition" } }
            shards.forEachIndexed { index, classes ->
                val releases = rolloutConsumers.filterKeys { it in classes }.values.flatten().toSortedSet()
                logger.info("Integration leg ${index + 1}: releases=$releases classes=$classes")
            }
            logger.lifecycle(
                "integration shard partition: ${names.size} classes in ${shards.size} shards of ${shards.map { it.size }}",
            )
        }
    }
val verifyIntegrationShardPublisher =
    tasks.register<Exec>("verifyIntegrationShardPublisher") {
        group = "verification"
        description = "Exercises scripts/salvage-partial-junit-xml.py via scripts/salvage-partial-junit-xml-test.py (#1308)."
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
        workingDir = rootProject.projectDir
        commandLine("python3", rootProject.file("scripts/salvage-partial-junit-xml-test.py").absolutePath)
    }
tasks.named("check") { dependsOn(verifyIntegrationShardPartition, verifyIntegrationShardPublisher) }

// #1367 — the releases of the configuration rollout. `shipped` is a byte copy of this checkout's boot JAR. Every other
// release is a complete build of a copy of the tracked files with the overlays of src/test/resources/configuration-rollout/
// releases/ applied to the copy, so its catalog, manual, exports and JAR come from the ordinary tasks. The copies and the
// results stay under this module's build directory. No staged build reads or writes a build cache.

/** One line of releases.tsv. `parent` and `step` are null for `-`. */
data class RolloutRelease(
    val name: String,
    val parent: String?,
    val reader: Int,
    val adapters: String,
    val step: String?,
)

val rolloutRoot = layout.buildDirectory.dir("configuration-rollout")
val rolloutReleases =
    providers
        .fileContents(rolloutOverlays.file("releases.tsv"))
        .asText
        .get()
        .lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            val (name, parent, reader, adapters, step) = line.split('\t')
            RolloutRelease(name, parent.takeIf { it != "-" }, reader.toInt(), adapters, step.takeIf { it != "-" })
        }.associateBy { it.name }

/** The catalog steps of a release, its oldest ancestor's first. */
fun rolloutSteps(release: RolloutRelease): List<String> =
    generateSequence(release) { it.parent?.let(rolloutReleases::getValue) }.mapNotNull { it.step }.toList().reversed()

val suiteSource = Regex("^tests/[^/]+/src/(?!test/resources/configuration-rollout/releases/)")

/**
 * The tracked files and the new ones that git does not ignore: no build output and no local configuration. The sources of the two
 * suites are left out too. No release task reads them, and an edit of a case would otherwise build every release again.
 */
val rolloutSources =
    providers
        .exec {
            workingDir = rootProject.projectDir
            commandLine("git", "ls-files", "-z", "--cached", "--others", "--exclude-standard")
        }.standardOutput.asText
        .map { listed ->
            listed.split('\u0000').filter { path ->
                path.isNotEmpty() && !suiteSource.containsMatchIn(path) && rootProject.file(path).isFile
            }
        }

/** Every release of one candidate says the same commit and time. */
val rolloutPin =
    providers
        .exec {
            workingDir = rootProject.projectDir
            commandLine("git", "show", "-s", "--format=%H %ct", "HEAD")
        }.standardOutput.asText
        .map { it.trim().split(' ') }

/** Replaces the one occurrence of [target] in [file]. None or several means the overlay no longer fits its source. */
fun patchOnce(
    file: File,
    target: String,
    replacement: String,
) {
    val text = file.readText()
    val found = text.split(target).size - 1
    check(found == 1) { "${file.name} holds the overlay's target $found times instead of once" }
    file.writeText(text.replace(target, replacement))
}

fun stageRolloutRelease(
    release: RolloutRelease,
    overlays: File,
    staged: File,
) {
    staged.deleteRecursively()
    rolloutSources.get().forEach { path -> rootProject.file(path).copyTo(staged.resolve(path)) }
    staged.resolve("gradlew").setExecutable(true)
    val steps = rolloutSteps(release).map { overlays.resolve("settings/$it.yml").readText() }
    check(steps.none { "spring.datasource.hikari" in it }) { "a rollout overlay touches a metadata pool entry" }
    val keys = steps.flatMap { step -> Regex("""(?m)^  - key: (\S+)$""").findAll(step).map { it.groupValues[1] } }.distinct()
    val catalog = staged.resolve("config/settings.yml")
    patchOnce(catalog, "\nreference:\n", "\n" + steps.joinToString("\n") + "\nreference:\n")
    val placed = "\n      - datapipelines.ui.actively-developed-days\n"
    patchOnce(catalog, placed, placed + keys.joinToString("") { "      - $it\n" })
    val wiring = "modules/web/src/main/kotlin/co/datapipelines/web/configuration"
    val adapters =
        when (release.adapters) {
            "none" -> emptyList()
            "window" -> listOf("rolloutWindow()")
            "both" -> listOf("rolloutWindow()", "rolloutBatch()")
            "idle" -> listOf("rolloutWindow()", "rolloutBatch(serving = false)")
            else -> error("${release.name} names no adapter set")
        }
    if (adapters.isNotEmpty()) {
        overlays.resolve("adapters/RolloutSettingAdapter.kt.txt").copyTo(staged.resolve("$wiring/RolloutSettingAdapter.kt"))
        val delivered = "ActivityWindowAdapter { window.ifAvailable }"
        patchOnce(staged.resolve("$wiring/ConfigurationStartupFactory.kt"), delivered, (listOf(delivered) + adapters).joinToString())
    }
    if (release.reader != 1) {
        val engine = "modules/application/src/main/kotlin/co/datapipelines/application/configuration/ConfigurationEngine.kt"
        val contract = "const val READER_CONTRACT_VERSION = "
        patchOnce(staged.resolve(engine), "${contract}1\n", "$contract${release.reader}\n")
    }
}

/** One nested build of a staged release. It runs in this build's own process and under its worker limit. */
fun GradleBuild.buildsRolloutRelease(
    release: RolloutRelease,
    phase: String,
    requested: List<String>,
) {
    val staged = rolloutRoot.get().dir("staged/${release.name}").asFile
    buildName = "configuration-release-${release.name}-$phase"
    dir = staged
    tasks = requested
    startParameter.isBuildCacheEnabled = false
    // Gradle leaves .gitignore out of a directory it has read, so as an input it comes and goes. It decides nothing in a release.
    val judged = rolloutSources.map { paths -> paths.filterNot { it.endsWith(".gitignore") }.map(rootProject::file) }
    inputs.files(judged).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rolloutOverlays).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("pin", rolloutPin)
    outputs.cacheIf { false }
    doFirst {
        val (commit, seconds) = rolloutPin.get()
        startParameter.projectProperties =
            startParameter.projectProperties.filterKeys { !it.startsWith("dp.") || it.startsWith("dp.test.") } +
            mapOf(
                "datapipelines.commit" to commit,
                "datapipelines.buildTime" to Instant.ofEpochSecond(seconds.toLong()).toString(),
            )
    }
}

fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** The one catalog that the application packaged in [jar] reads. */
fun nestedCatalog(jar: File): String =
    ZipFile(jar).use { outer ->
        val modules = outer.stream().toList().filter { it.name.startsWith("BOOT-INF/lib/") && it.name.endsWith(".jar") }
        val found =
            modules.flatMap { module ->
                ZipInputStream(outer.getInputStream(module)).use { inner ->
                    generateSequence { inner.nextEntry }.filter { it.name == "config/settings.yml" }.map { inner.readBytes().decodeToString() }.toList()
                }
            }
        found.singleOrNull() ?: throw GradleException("${jar.name} packages ${found.size} settings catalogs instead of one")
    }

/** The lines of the setting [key] in [catalog]. */
fun catalogEntry(
    catalog: String,
    key: String,
): String =
    catalog
        .split(Regex("(?m)^(?=  - key: |reference:)"))
        .singleOrNull { it.startsWith("  - key: $key\n") }
        ?.trimEnd()
        ?: throw GradleException("the catalog does not hold $key once")

val poolEntries = listOf("spring.datasource.hikari.maximum-pool-size", "spring.datasource.hikari.connection-timeout")

/** Writes what [jar] is into its directory, after checking that its own catalog holds the two metadata pool entries as tracked. */
fun recordRelease(
    jar: File,
    facts: List<String>,
) {
    val catalog = nestedCatalog(jar)
    val tracked = rootProject.file("config/settings.yml").readText()
    for (key in poolEntries) {
        check(catalogEntry(catalog, key) == catalogEntry(tracked, key)) { "${jar.name} states $key differently" }
    }
    val pool = poolEntries.map { sha256(catalogEntry(catalog, it).encodeToByteArray()) }
    val lines =
        facts +
            listOf(
                "commit=${rolloutPin.get().first()}",
                "catalog=${sha256(catalog.encodeToByteArray())}",
                "pool=${pool.joinToString(",")}",
                "sha256=${sha256(jar.readBytes())}",
            )
    jar.resolveSibling("release.properties").writeText(lines.joinToString("\n", postfix = "\n"))
}

var previousRelease: TaskProvider<*>? = null
val rolloutProducers =
    rolloutReleases.values.associate { release ->
        val suffix = release.name.replaceFirstChar(Char::uppercase)
        val staged = rolloutRoot.map { it.dir("staged/${release.name}") }
        val released = rolloutRoot.map { it.dir("releases/${release.name}") }
        val before = previousRelease
        // The manual is written first. The web module packages it, and declares no order towards the task that writes it.
        val reference =
            tasks.register<GradleBuild>("configurationReference$suffix") {
                buildsRolloutRelease(release, "reference", listOf(":modules:application:generateSettingsReference"))
                outputs.files(staged.map { listOf(it.file("config/settings.yml"), it.file("docs/configuration.md")) })
                before?.let { mustRunAfter(it) }
                doFirst { stageRolloutRelease(release, rolloutOverlays.asFile, staged.get().asFile) }
            }
        val producer =
            tasks.register<GradleBuild>("configurationRelease$suffix") {
                group = "verification"
                description = "Builds the ${release.name} release of the configuration rollout from a staged copy of this checkout (#1367)."
                dependsOn(reference)
                buildsRolloutRelease(
                    release,
                    "package",
                    listOf(":modules:web:websiteExport", ":modules:mcp-server:docsExport", ":modules:app:bootJar"),
                )
                outputs.dir(released)
                doLast {
                    val target = released.get().asFile.apply { deleteRecursively() }
                    val source = staged.get().asFile
                    val jar = source.resolve("modules/app/build/libs/datapipelines-app.jar").copyTo(target.resolve("${release.name}.jar"))
                    source.resolve("config/settings.yml").copyTo(target.resolve("settings.yml"))
                    source.resolve("build/skill-docs").copyRecursively(target.resolve("skill-docs"))
                    val site = source.resolve("modules/web/build/website-export")
                    site.walkTopDown().filter { it.isFile && it.extension in setOf("html", "md", "txt", "xml") }.forEach {
                        it.copyTo(target.resolve("website").resolve(it.relativeTo(site)))
                    }
                    check(nestedCatalog(jar) == target.resolve("settings.yml").readText()) { "${jar.name} packages another catalog" }
                    val overlay = rolloutSteps(release).map { sha256(rolloutOverlays.file("settings/$it.yml").asFile.readBytes()) }
                    recordRelease(
                        jar,
                        listOf(
                            "name=${release.name}",
                            "parent=${release.parent ?: "shipped"}",
                            "reader=${release.reader}",
                            "adapters=${release.adapters}",
                            "overlays=${overlay.joinToString(",")}",
                        ),
                    )
                }
            }
        previousRelease = producer
        release.name to producer
    }

val configurationReleaseShipped =
    tasks.register<Copy>("configurationReleaseShipped") {
        group = "verification"
        description = "Copies this checkout's boot JAR as the control of the configuration rollout (#1367)."
        from(project(":modules:app").tasks.named("bootJar")) { rename { "shipped.jar" } }
        val target = rolloutRoot.map { it.dir("releases/shipped") }
        into(target)
        inputs.property("pin", rolloutPin)
        doLast {
            val jar = target.get().file("shipped.jar").asFile
            val built = project(":modules:app").tasks.named<Jar>("bootJar").get().archiveFile.get().asFile
            check(sha256(jar.readBytes()) == sha256(built.readBytes())) { "the control is not a copy of the boot JAR" }
            recordRelease(jar, listOf("name=shipped", "parent=-", "reader=1", "adapters=none", "overlays="))
        }
    }

tasks.register("configurationTestReleases") {
    group = "verification"
    description = "Builds every release of the configuration rollout (#1367)."
    dependsOn(configurationReleaseShipped, rolloutProducers.values)
}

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

/** Whether this run of [task] can select a case of the class [name], by its filter and the invocation's `--tests`. */
fun selects(
    task: Test,
    name: String,
): Boolean =
    listOf(task.filter.includePatterns, requestedTests(task)).all { patterns ->
        // What follows the last dot may name a method.
        patterns.isEmpty() || patterns.any { namesClass(it, name) || namesClass(it.substringBeforeLast('.'), name) }
    } && task.filter.excludePatterns.none { namesClass(it, name) }

// A leg or a filtered run builds what its own rollout classes start, and no other run builds a release (#1367). A shard stages
// its classes and sets no filter, so its class list is read as well. The filter is complete only when Gradle draws the task
// graph, so both providers read it then.
tasks.named<Test>("test") {
    val selected = rolloutConsumers.filterKeys { shardClasses == null || it in shardClasses }
    val releases = provider { selected.filterKeys { selects(this, it) }.values.flatten().distinct() }
    dependsOn(releases.map { names -> names.map { "configurationRelease" + it.replaceFirstChar(Char::uppercase) } })
    inputs
        .files(releases.map { names -> names.map { rolloutRoot.get().file("releases/$it/$it.jar") } })
        .withPropertyName("rolloutReleases")
        .withPathSensitivity(PathSensitivity.NONE)
    systemProperty("dp.rollout.releases", rolloutRoot.get().dir("releases").asFile.absolutePath)
}

// #1367 — the rollout matrix. `matrix.tsv` names every case that proves T1–T14 and B1–B6 of the configuration design. This task
// reads it against the snapshots of one finished run, never against whatever this checkout's report directories hold.

/** One line of matrix.tsv: [case] of [type] ran [runs] times and passed. `state` says what it started from. */
data class RolloutRow(
    val id: String,
    val owner: String,
    val task: String,
    val type: String,
    val case: String,
    val runs: Int,
    val state: String,
)

/** One command of the run and the reports that were copied when it ended. */
data class RolloutSnapshot(
    val label: String,
    val started: Instant,
    val ended: Instant,
    val directory: File,
)

/** The results of one class or script in one snapshot, by case, and what the class printed. */
data class RolloutReport(
    val snapshot: String,
    val results: List<Pair<String, String>>,
    val printed: List<String>,
)

/** What each packaged case has to prove. It is written here and not read from the matrix, so a lost row is a finding. */
val rolloutRequired =
    mapOf(
        "ConfigurationRolloutIntegrationTest" to
            mapOf(
                "promotionAndSkippedSteps" to "T4 T9 T13 T14 B3",
                "upgradeAcrossCommit" to "T7 T14",
                "jointHelp" to "T1 T2 B2",
                "receiptAcrossHttp" to "T6 T7 T10 B1",
                "rotateAcrossCommit" to "T9 T13 T14 B3",
            ),
        "ConfigurationRolloutStateIntegrationTest" to
            mapOf(
                "shippedImport" to "T4 T6 T12 B3",
                "importAcrossCommit" to "T4 T12",
                "degradedAndResumed" to "T8 T9 B4",
                "repairHead" to "T6 T9 T12",
                "restoreBeneathSurvivors" to "T8 T9 T12 B3",
                "expiryAndRetirement" to "T8 B5",
                "hostOnly" to "T9 T10 B6",
            ),
        "ConfigurationRolloutPackagedIntegrationTest" to
            mapOf(
                "packagedVectors" to "T1 T3 T6 T7 T13 B1",
                "compatibleAndFenced" to "T8 T9 T12 B4",
            ),
        "ConfigurationRolloutBrowserTest" to
            mapOf(
                "firstChartOnBoth" to "T3 T4 T5 T8 T10 B6",
                "browserHelp" to "T2 T3 B2",
            ),
    )
val rolloutIds = (1..14).map { "T$it" } + (1..6).map { "B$it" }

fun rolloutRows(matrix: File): List<RolloutRow> =
    matrix.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
        val cells = line.split('\t')
        check(cells.size == 9 && cells.none { it.isBlank() }) { "matrix.tsv: a row needs nine filled cells: $line" }
        RolloutRow(cells[0], cells[2], cells[3], cells[4], cells[5], cells[6].toInt(), cells[7])
    }

/** The matrix alone: the exact set of IDs, and each packaged case with each of its IDs under this lane's own class. */
fun matrixFindings(rows: List<RolloutRow>): List<String> {
    val ids = rows.map { it.id }.toSet()
    val own = rows.filter { it.owner == "lane" }.map { Triple(it.type.substringAfterLast('.'), it.case, it.id) }.toSet()
    val required = rolloutRequired.flatMap { (type, cases) -> cases.flatMap { (case, all) -> all.split(' ').map { Triple(type, case, it) } } }
    return (rolloutIds - ids).map { "$it has no row" } +
        (ids - rolloutIds.toSet()).map { "$it is no check of the design" } +
        (required - own).map { (type, case, id) -> "the packaged proof $type.$case is missing for $id" } +
        (own - required.toSet()).map { (type, case, id) -> "$type.$case is no packaged proof of $id" } +
        rows.groupBy { listOf(it.id, it.type, it.case) }.filterValues { it.size > 1 }.keys.map { "$it is listed twice" }
}

/** The snapshots that the manifest of the run names, each from this very commit, with a clean tree and a passed command. */
fun rolloutSnapshots(
    results: File,
    head: String,
    findings: MutableList<String>,
): List<RolloutSnapshot> {
    val lines = results.resolve("run-manifest.jsonl").readLines().map { groovy.json.JsonSlurper().parseText(it) as Map<*, *> }
    val labels = lines.map { it["label"] as String }.filter { it != "-" }
    labels.groupBy { it }.filterValues { it.size > 1 }.keys.forEach { findings += "the label $it was used twice" }
    results.listFiles().orEmpty().filter { it.isDirectory && it.name !in labels }.forEach { findings += "${it.name} is not in the manifest" }
    for (line in lines) {
        val named = "${line["label"]} at ${line["started"]}"
        if (line["head"] != head) findings += "$named ran another commit"
        if (line["dirty_paths"] != 0) findings += "$named ran a changed tree"
        if (line["exit"] != 0) findings += "$named did not pass"
    }
    return lines.filter { it["label"] != "-" }.map { line ->
        val label = line["label"] as String
        val times = listOf("started", "ended").map { Instant.parse(line[it] as String) }
        RolloutSnapshot(label, times.first(), times.last(), results.resolve(label))
    }
}

/** The JUnit results in [file], or a finding if the report is older or newer than the command it is said to come from. */
fun junitReport(
    file: File,
    snapshot: RolloutSnapshot,
    findings: MutableList<String>,
): RolloutReport {
    val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    val suite = factory.newDocumentBuilder().parse(file).documentElement
    val at = Instant.parse(suite.getAttribute("timestamp").let { if (it.endsWith("Z")) it else "${it}Z" })
    if (at < snapshot.started || at > snapshot.ended) findings += "${file.name} in ${snapshot.label} is stale"
    val cases = suite.getElementsByTagName("testcase")
    val results =
        (0 until cases.length).map { index ->
            val case = cases.item(index) as org.w3c.dom.Element
            val verdict = listOf("failure", "error", "skipped").firstOrNull { case.getElementsByTagName(it).length > 0 } ?: "passed"
            case.getAttribute("name") to verdict
        }
    val printed = suite.getElementsByTagName("system-out")
    return RolloutReport(snapshot.label, results, (0 until printed.length).flatMap { printed.item(it).textContent.lines() })
}

/** The top-level cases of a TAP file. A `# SKIP` or `# TODO` line did not run its case. */
fun tapReport(
    file: File,
    snapshot: RolloutSnapshot,
): RolloutReport {
    val line = Regex("""^(ok|not ok) \d+ - (.*?)(?: # (SKIP|TODO|time=).*)?$""")
    val results =
        file.readLines().mapNotNull(line::matchEntire).map { found ->
            val (verdict, name, directive) = found.destructured
            name to if (verdict == "ok" && directive !in setOf("SKIP", "TODO")) "passed" else "$verdict $directive".trim()
        }
    return RolloutReport(snapshot.label, results, emptyList())
}

/** What the packaged classes said about their own runs: the build behind each release, each boot, and which boots a case saw. */
fun observationFindings(
    rows: List<RolloutRow>,
    reports: Map<String, List<RolloutReport>>,
): List<String> {
    fun fields(line: String) = line.split(' ').drop(1).associate { it.substringBefore('=') to it.substringAfter('=', "") }
    val own = rows.filter { it.owner == "lane" }
    val printed = own.map { it.type }.distinct().flatMap { reports[it].orEmpty() }.flatMap { it.printed }
    val hashes = printed.filter { it.startsWith("event=rollout.launch ") }.map(::fields).groupBy({ it["release"] }, { it["sha256"] })
    val boots = printed.filter { it.startsWith("event=rollout.boot ") }.map { fields(it)["boot"] }
    val cases = printed.filter { it.startsWith("event=rollout.case ") }.map(::fields).groupBy { it["name"] }
    val findings = mutableListOf<String>()
    hashes.filterValues { it.distinct().size != 1 }.keys.forEach { findings += "the release $it was not one build" }
    if (hashes.values.map { it.first() }.distinct().size != hashes.size) findings += "two releases are the same build"
    if (boots.isEmpty() || boots.distinct().size != boots.size) findings += "the boots of the run are not distinct"
    for ((case, state) in own.map { it.case to it.state }.distinct()) {
        val said = cases[case]?.singleOrNull()
        val wanted = state.substringBefore(' ').split(';').associate { it.substringBefore('=') to it.substringAfter('=') }
        when {
            said == null -> findings += "$case left no observation, or several"
            said["releases"] != wanted["releases"] -> findings += "$case started ${said["releases"]} instead of ${wanted["releases"]}"
            else ->
                for (count in listOf("boots", "seen")) {
                    if (said.getValue(count).toInt() < wanted.getValue(count).toInt()) findings += "$case has too few $count: ${said[count]}"
                }
        }
    }
    return findings
}

tasks.register("verifyConfigurationRolloutMatrix") {
    group = "verification"
    description = "Fails unless the finished run in CONFIGURATION_ROLLOUT_RESULTS proves every row of the rollout matrix (#1367)."
    val results = providers.environmentVariable("CONFIGURATION_ROLLOUT_RESULTS")
    val matrix =
        providers
            .gradleProperty("dp.rollout.matrix")
            .map(::File)
            .orElse(provider { file("src/test/resources/configuration-rollout/matrix.tsv") })
    outputs.upToDateWhen { false }
    doLast {
        val rows = rolloutRows(matrix.get())
        val findings = matrixFindings(rows).toMutableList()
        val directory = File(checkNotNull(results.orNull) { "CONFIGURATION_ROLLOUT_RESULTS names no finished run" })
        val snapshots = rolloutSnapshots(directory, rolloutPin.get().first(), findings)
        val reports = mutableMapOf<String, MutableList<RolloutReport>>()
        for (snapshot in snapshots) {
            snapshot.directory.walkTopDown().filter { it.isFile }.sorted().forEach { file ->
                val report = if (file.extension == "tap") tapReport(file, snapshot) else junitReport(file, snapshot, findings)
                val module = file.relativeTo(snapshot.directory).path.substringBefore("/build/").replace('/', ':')
                val type = file.name.removePrefix("TEST-").removeSuffix(".xml").removeSuffix(".tap")
                reports.getOrPut(":$module:$type") { mutableListOf() } += report
            }
        }
        for (row in rows) {
            val found = reports["${row.task.substringBeforeLast(':')}:${row.type}"].orEmpty()
            if (found.isEmpty()) findings += "${row.id}: ${row.type} is in no snapshot"
            for (report in found) {
                val cases = report.results.filter { (name) -> name == row.case || name.startsWith("${row.case}(") || name.startsWith("${row.case}[") }
                val bad = cases.filter { it.second != "passed" }
                if (cases.size != row.runs) findings += "${row.id}: ${row.case} ran ${cases.size} times in ${report.snapshot}, not ${row.runs}"
                if (bad.isNotEmpty()) findings += "${row.id}: ${row.case} is ${bad.first().second} in ${report.snapshot}"
            }
        }
        findings += observationFindings(rows, reports.mapKeys { it.key.substringAfterLast(':') })
        if (findings.isNotEmpty()) throw GradleException("the rollout matrix has ${findings.size} findings:\n  " + findings.joinToString("\n  "))
        logger.lifecycle("rollout matrix: ${rows.size} rows, ${rolloutIds.size} checks, ${snapshots.size} snapshots")
    }
}

// #1239: scripts/rehearse-oauth-grants-downgrade.py runs a fixture of these sources as a process of its own.
tasks.register("prepareOauthGrantsRehearsal") {
    group = "verification"
    description = "Writes this checkout's absolute test classpath for the OAuth grants downgrade rehearsal."
    dependsOn(tasks.named("testClasses"))
    val runtimeClasspath = sourceSets["test"].runtimeClasspath
    val classpathFile = layout.buildDirectory.file("oauth-grants-rehearsal.classpath")
    outputs.file(classpathFile)
    outputs.upToDateWhen { false }
    doLast {
        classpathFile.get().asFile.writeText(runtimeClasspath.asPath + "\n")
    }
}
