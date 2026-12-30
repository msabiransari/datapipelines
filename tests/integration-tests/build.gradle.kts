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
val integrationShard =
    providers.gradleProperty(IntegrationShards.PROPERTY).orNull?.let { IntegrationShards.parseShard(it) }
val shardClasses: List<String>? =
    integrationShard?.let { shard ->
        IntegrationShards.partition(integrationTestSources, shard.index, shard.count).also { selected ->
            require(selected.isNotEmpty()) {
                "-P${IntegrationShards.PROPERTY}=${shard.index}/${shard.count} selects no class from $integrationTestSources"
            }
        }
    }
// #1308: a 71-class shard holds shared-context groups of up to 23 classes, which exceed per-worker
// capacity at >=4 forks. Pin sharded runs to 1 fork (matching CI); unsharded local runs keep
// dp.test.forks.e2e unchanged.
val effectiveE2eForks = if (integrationShard != null) 1 else e2eForks
// #1259 / #1308: keep shared-context groups contiguous within one worker JVM and one 64-class batch across all fork counts.
balanceIntegrationTestForks(effectiveE2eForks, forkEvery = 64, selectedClasses = shardClasses)

// 025 B4: the jar smoke (JarSmokeE2eTest) boots the REAL bootJar — the packaged
// classpath, not exploded classes. The task dependency guarantees the jar exists and is
// current whenever the suite runs; the test itself fails with build instructions if the
// file is missing (never silently skips — a guard that can skip is not a guard).
tasks.named<Test>("test") {
    dependsOn(":modules:app:bootJar")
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
            val shards = IntegrationShards.verifyPartition(integrationTestSources)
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
