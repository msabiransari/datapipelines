import com.sun.security.auth.module.UnixSystem
import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.gradle.api.GradleException
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.artifacts.dsl.LockMode
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.dependencyLocking
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jlleitschuh.gradle.ktlint.KtlintExtension
import org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Build conventions applied to every module (module-structure.md §7).
 *
 * Configures: the JDK 21 toolchain (§7.2), strict Kotlin compilation, the
 * Spring Boot BOM as a dependency platform, the JUnit 5 + MockK + Kotest test
 * stack (§7.4), ktlint + detekt (§7.3), Kover coverage verification (§7.7),
 * and STRICT dependency locking (§7.6).
 *
 * ## Rule: ONE JUnit Platform TestEngine per Test task
 *
 * A `Test` task must have exactly one engine on its runtime classpath — Jupiter.
 * Kotest is present for its **assertions** (`kotest-assertions-core`), which are
 * engine-independent; `kotest-runner-junit5` is deliberately absent because it
 * registers a second engine via `META-INF/services`.
 *
 * This is not stylistic. Measured on 2026-08-08, same machine, back-to-back,
 * 8 × (`gradlew clean` + `gradlew build`) per arm:
 *
 * | Engines on the test classpath | Failures |
 * |---|---|
 * | Jupiter only                  | **0 / 8** |
 * | Jupiter + Kotest              | **2 / 8** |
 *
 * Both failures were corrupted Gradle 9.6 test-result state, not test failures:
 * one `java.io.EOFException` from a truncated `results-generic.bin`, and one run
 * where the test task silently produced no results at all and the build would
 * have reported success having executed ZERO tests.
 *
 * If a module genuinely needs Kotest spec styles (`StringSpec`, `FunSpec`, …), it
 * adds `kotest-runner-junit5` to its **own** build file and gives those specs
 * their **own** `Test` task, so the two engines never share one task run. Do not
 * add the runner back here.
 *
 * Deviations from the §7.1 sketch, both deliberate and both reported at P0:
 *  - `-Xcontext-receivers` is NOT set. The flag was removed from the Kotlin
 *    compiler in 2.2; on the pinned 2.4.21 it is a hard error, and with
 *    `allWarningsAsErrors` there is no soft-landing. Context parameters
 *    (`-Xcontext-parameters`) are the successor, and nothing in v1 needs them
 *    yet, so no replacement flag is set.
 *  - The Spring Boot BOM is imported as a Gradle `platform()` rather than via
 *    the `io.spring.dependency-management` plugin. Same effect (BOM-managed
 *    versions, §6 gate G2 step 3) without the legacy plugin, and a non-enforced
 *    platform lets the Kotlin plugin's newer stdlib win over the BOM's kotlin-bom.
 */
class CommonConventionsPlugin : Plugin<Project> {
    // The convention script: one block per convention, in the order the plugins it configures are
    // applied. Its length and branch count are the number of conventions; #724 lints buildSrc
    // without restructuring it.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    override fun apply(project: Project) {
        project.plugins.apply("org.jetbrains.kotlin.jvm")
        // kotlin-spring (allopen): opens @Component/@Configuration/@Transactional
        // classes for CGLIB proxying so no `open` keyword is needed (§8.4).
        project.plugins.apply("org.jetbrains.kotlin.plugin.spring")
        project.plugins.apply("java-library")
        project.plugins.apply("org.jlleitschuh.gradle.ktlint")
        project.plugins.apply("io.gitlab.arturbosch.detekt")
        project.plugins.apply("org.jetbrains.kotlinx.kover")

        val libs = project.extensions.getByType<VersionCatalogsExtension>().named("libs")

        fun lib(alias: String) =
            libs.findLibrary(alias).orElseThrow {
                IllegalStateException("Version catalog alias '$alias' is missing from gradle/libs.versions.toml")
            }

        project.extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
        }

        project.extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(JDK_VERSION)
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_21)
                freeCompilerArgs.add("-Xjsr305=strict")
                allWarningsAsErrors.set(true)
            }
        }

        project.dependencies {
            // BOM: every catalog entry declared without a version resolves here.
            add("implementation", platform(lib("spring-boot-dependencies")))
            add("testImplementation", platform(lib("spring-boot-dependencies")))

            // The Jackson 2 and Netty security platforms and the Tomcat constraints retired with the
            // Boot 4.1.4 move (#834, 2026-12-24): its BOM manages jackson-2-bom 2.21.9, netty-bom
            // 4.2.22.Final and Tomcat 11.0.30, above every advisory those overrides closed.

            // QUALIFIED DRIVER HOLDS (#834, 2026-12-24): the Boot 4.1.4 BOM moves the six JDBC drivers the
            // product qualifies by measurement, so each is held at its qualified version with a `strictly`
            // constraint (the rich versions and their rationale are the driver entries in libs.versions.toml).
            // A constraint selects the version of a driver a configuration already resolves and adds none, so
            // the optional MySQL and Oracle builds keep their flags. Requalification: #1036 and #1085.
            for (driver in listOf("h2", "sqlite-jdbc", "mysql-connector-j", "mssql-jdbc", "ojdbc11", "postgresql")) {
                for (configuration in listOf("implementation", "testImplementation")) {
                    constraints.add(configuration, lib(driver)) {
                        because("#834: held at the qualified driver version until requalification (#1036, #1085)")
                    }
                }
            }
            // SECURITY OVERRIDE (2026-09-13, GHSA-hjcp-jmpx-g3qm / GHSA-hf6x-8p5f-cgmf /
            // GHSA-v3jc-474w-2wm6; GHSA-72q8-9rgw-5g6j httpclient5 < 5.6.4 added 2026-12-24, #834):
            // httpcomponents 5 ships no BOM of its own; the three artifacts the test S3 client pulls
            // transitively are held at these floors by constraints. On Boot 4.1.4 the BOM's versions are
            // higher, so they are the ones selected; the floors stay.
            // Rationale + retirement condition on the `httpcomponents-*` entries in libs.versions.toml.
            for (artifact in listOf("httpclient5", "httpcore5", "httpcore5-h2")) {
                for (configuration in listOf("implementation", "testImplementation")) {
                    constraints.add(configuration, lib(artifact)) {
                        because(
                            "GHSA-hjcp-jmpx-g3qm / GHSA-hf6x-8p5f-cgmf / GHSA-v3jc-474w-2wm6: httpclient5 < 5.6.3, httpcore5 < 5.4.3; " +
                                "GHSA-72q8-9rgw-5g6j: httpclient5 < 5.6.4",
                        )
                    }
                }
            }
            // SECURITY OVERRIDE (2026-11-02, GHSA-gwq9-9ffj-mvrv / GHSA-q233-g92q-qxp6 /
            // GHSA-xqrx-qh46-34m7): snappy-java < 1.1.10.9 arrives through the lake graph
            // (parquet-hadoop, avro, hadoop-client-*) with no BOM of its own; held by the
            // same constraint mechanism. Rationale + retirement condition on the `snappy`
            // entry in libs.versions.toml.
            for (configuration in listOf("implementation", "testImplementation")) {
                constraints.add(configuration, lib("snappy-java")) {
                    because("GHSA-gwq9-9ffj-mvrv / GHSA-q233-g92q-qxp6 / GHSA-xqrx-qh46-34m7: snappy-java < 1.1.10.9")
                }
            }

            add("testImplementation", lib("junit-jupiter"))
            add("testImplementation", lib("mockk"))
            // Kotest ASSERTIONS only — deliberately NOT kotest-runner-junit5.
            //
            // module-structure.md §7.4 is explicit about the split: "JUnit 5 as the
            // platform" and "Kotest for assertion library". `kotest-assertions-core`
            // supplies the matchers (`shouldBe`, `shouldContainExactly`); the runner
            // supplies a JUnit Platform TestEngine, which is needed only to execute
            // Kotest *spec* classes (StringSpec/FunSpec/…). Nothing in this repo uses
            // one. (§7.1's older code sketch lists `libs.kotest.runner`; §7.4's prose
            // is the convention, and adding the runner here was my error at P0.)
            //
            // It is not merely unused — it is actively harmful. kotest-runner-junit5
            // registers io.kotest.runner.junit.platform.KotestJunitPlatformTestEngine
            // through META-INF/services, so EVERY test JVM loaded a SECOND TestEngine
            // that discovers zero tests, alongside the Jupiter engine. That engine has
            // open incompatibility reports against Gradle 9 (kotest#5013: "could not
            // be instantiated"; plus reports of it discovering tests without reporting
            // them back to Gradle), and Gradle 9's test-result store surfaced exactly
            // that class of fault here as an intermittent
            // `EOFException` / truncated `results-generic.bin` in
            // SerializableTestResultStore.hasResults.
            //
            // A module that genuinely wants Kotest spec styles adds the runner to its
            // OWN build file and owns the Gradle 9 compatibility question there —
            // it does not come back into the shared conventions.
            add("testImplementation", lib("kotest-assertions-core"))
            add("testRuntimeOnly", lib("junit-platform-launcher"))
        }

        project.extensions.configure<KtlintExtension> {
            version.set(KTLINT_VERSION)
            // ktlint's own reporting; detekt covers static analysis.
            filter {
                exclude { it.file.path.contains("${project.layout.buildDirectory.get()}") }
            }
        }

        // A ktlint check task's stored output is not a function of its inputs (#689): on a
        // REMOVED-only source change the plugin's incremental path finds no files to lint,
        // returns before rewriting `discoveredErrors`, and Gradle stores the UNTOUCHED
        // previous output under the new tree's cache key — so another checkout with the
        // same relative sources is served findings named by THIS checkout's absolute
        // paths (reproduced 2026-10-24: a clean tree failed lint on a scratch test it
        // never contained). Keep worker outputs out of the build cache. Up-to-date and
        // modified-only incremental behavior remain; source removals are handled below (#703).
        // The reports half (`ktlint*Check`, GenerateReportsTask) stays cacheable by the
        // contents of `discoveredErrors`; it cannot repair stale upstream findings.
        project.tasks.withType<BaseKtLintCheckTask>().configureEach {
            outputs.cacheIf(UNCACHEABLE_LINT_FINDINGS) { false }
            // BaseKtLintCheckTask.getChangedSources drops REMOVED files, and runLint's
            // empty-set skip leaves discoveredErrors untouched (ktlint-gradle 14.2.0).
            // A lazy, non-file input invalidates incremental history when membership
            // changes: Gradle then reports every current source as ADDED (#703).
            // Content-only edits keep this inventory stable and lint incrementally.
            val projectDirectory = project.layout.projectDirectory.asFile
            inputs.property(
                KTLINT_SOURCE_INVENTORY,
                project.provider { source.files.map { it.relativeTo(projectDirectory).invariantSeparatorsPath }.sorted() },
            )
        }

        project.extensions.configure<DetektExtension> {
            buildUponDefaultConfig = true
            allRules = false
            config.setFrom(project.rootProject.file("config/detekt/detekt.yml"))
            baseline = project.rootProject.file("config/detekt/baseline.xml").takeIf { it.exists() }
        }

        project.tasks.withType<Detekt>().configureEach {
            jvmTarget = "21"
            reports {
                html.required.set(true)
                xml.required.set(false)
                txt.required.set(false)
                sarif.required.set(false)
                md.required.set(false)
            }
        }

        project.tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            // Most tests run the local case (env local, a localhost base URL), which signs in without an
            // authenticator (#1417). They prove MFA, so every test JVM and each process it starts asks for
            // it; a test of the local case overrides the setting for its own context.
            environment("DATAPIPELINES_AUTH_MFA_REQUIRED", "true")
            // Test-JVM parallelism (DEVELOPMENT.md §9.5; the knobs are documented in
            // gradle.properties). Classes are split across `dp.test.forks` JVMs, each with a
            // `dp.test.heap` ceiling. A module that needs something else overrides in its own
            // build script AFTER this (tests/integration-tests: 6g; the two Testcontainers
            // suites: dp.test.forks.e2e). Providers, so a -P override is a tracked input.
            maxParallelForks =
                project.providers
                    .gradleProperty("dp.test.forks")
                    .orNull
                    ?.toIntOrNull()
                    ?.coerceAtLeast(1) ?: 1
            maxHeapSize = project.providers.gradleProperty("dp.test.heap").orNull ?: "1g"
            // Order-shuffle verification (round 060 §A): `./gradlew :m:test
            // -Pjunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random
            // -Pjunit.jupiter.execution.order.random.seed=<seed>` must reach the TEST JVM.
            // Read as GRADLE properties, not -D system properties: Gradle's -D stops at the
            // build JVM, and a config-time System.getProperty would be invisible to the
            // configuration cache — a changed seed could silently reuse the cached ordering.
            // Gradle properties are tracked CC inputs; absent (every normal gate run) nothing
            // is set and JUnit's deterministic default ordering applies.
            listOf(
                "junit.jupiter.testmethod.order.default",
                "junit.jupiter.testclass.order.default",
                "junit.jupiter.execution.order.random.seed",
                "versionLifecycle.sequences",
                "versionLifecycle.workers",
                "dp.chart.guard.workers",
            ).forEach { key ->
                project.providers
                    .gradleProperty(key)
                    .orNull
                    ?.let { value -> systemProperty(key, value) }
            }
            // A test JVM that HotSpot itself kills writes its error report into this task's
            // build/hs_err/ (#685, DEVELOPMENT.md §9.4), where CI's gate-reports artifact keeps
            // it; HotSpot's default is the JVM's cwd (the module directory), which nothing
            // collects. ErrorFile ALONE: -XX:+ErrorFileToStderr would send the report to stderr
            // INSTEAD of the file (measured on 21.0.12, #685 evidence 01). A provider with no
            // annotated property: the absolute path is resolved at execution and is not a task
            // input. HotSpot does not create a missing directory, so doFirst does.
            val crashFileDirectory = project.layout.buildDirectory.dir("hs_err")
            jvmArgumentProviders.add(
                object : org.gradle.process.CommandLineArgumentProvider {
                    override fun asArguments(): Iterable<String> {
                        val report =
                            crashFileDirectory
                                .get()
                                .asFile
                                .resolve("hs_err_pid%p.log")
                        return listOf("-XX:ErrorFile=" + report.path)
                    }
                },
            )
            doFirst { crashFileDirectory.get().asFile.mkdirs() }
            // Every test JVM's java.io.tmpdir is its own directory under the checkout's test temp
            // root (#983, DEVELOPMENT.md §9.7; TestTempRoot), never the shared temp directory: a
            // killed run's leftovers are then found by WHERE they are, and the next gate or pregate
            // of this checkout empties the root. A TestKit probe is handed its owning checkout
            // through TestTempRoot.OWNER_ENV by buildSrc's test task. The directory is created and
            // its parents verified before the JVM starts; a refused parent fails the task.
            val testTempDirectory =
                TestTempDirectory(
                    rootProjectDirectory = project.rootDir,
                    ownerCheckout = project.providers.environmentVariable(TestTempRoot.OWNER_ENV),
                    tmpdir = project.providers.environmentVariable("TMPDIR"),
                    projectSegment = TestTempRoot.segment(project.path),
                    taskName = name,
                )
            jvmArgumentProviders.add(testTempDirectory)
            doFirst { testTempDirectory.prepare() }
            // glibc's thread-stack cache is OFF in every test JVM (#685, DEVELOPMENT.md §9.4).
            // Syscall captures showed isolate threads leaving a protected page inside a stack
            // later reused by a Java thread; recursion faulted there with exit 139 and no
            // HotSpot report. Disabling reuse removed the measured failure without JSONata
            // changes. The attached-thread layout and signal-frame explanation is inferred.
            // Uncached, every thread gets a fresh mapping. Set at
            // execution, keeping any other tunable the environment already carries.
            doFirst {
                val stackCache = "glibc.pthread.stack_cache_size="
                val kept =
                    environment["GLIBC_TUNABLES"]
                        ?.toString()
                        .orEmpty()
                        .split(':')
                        .filter { it.isNotBlank() && !it.startsWith(stackCache) }
                environment("GLIBC_TUNABLES", (kept + (stackCache + "0")).joinToString(":"))
            }
            // If the platform discovers no tests at all, that is a broken test setup,
            // not a pass. Guards the "engine found nothing" half of the false-green.
            failOnNoDiscoveredTests.set(true)
            // The pregate runs with --build-cache (#480, DEVELOPMENT.md §9.4): compile and
            // detekt outputs may come from the cache, a test verdict or a ktlint worker output
            // never does (#689). A cached test task
            // would also leave the pregate without the fresh stage-2 evidence its guard
            // coverage requires (scripts/pregate-results-lib.sh pgres::guards_covered).
            outputs.cacheIf(UNCACHEABLE_VERDICT) { false }
            // The repository tree is an input of EVERY test task (#718, DEVELOPMENT.md §9.4).
            // Spec-drift and source-scan guards open repo files by walking up to
            // settings.gradle.kts — docs, the chart, scripts, the Dockerfile, other modules'
            // source TEXT, and in two scanners every tracked file — none of which is on the
            // test classpath. Undeclared, a docs-, chart- or comment-only edit left those
            // guards UP-TO-DATE and their previous verdict reported as this run's (#712).
            // RELATIVE: content and repo-relative path count, never the checkout's location
            // or an mtime. See RepoTestInputs for what is excluded and why.
            inputs
                .files(RepoTestInputs.files(project))
                .withPathSensitivity(PathSensitivity.RELATIVE)
                .withPropertyName(RepoTestInputs.PROPERTY)
            // The NAMES of the paths a guard asserts absent that the exclusions above hide (#728):
            // creating or removing one re-runs the guard; its content is never read.
            inputs.property(RepoTestInputs.EXISTENCE_PROPERTY, RepoTestInputs.existing(project))
            // The ONE-TestEngine rule (see this class's KDoc) enforced instead of merely
            // written down. `classpath` is this task's own input, so reading it here is
            // configuration-cache safe.
            doFirst { assertSingleTestEngine(classpath, path) }
            testLogging {
                events("passed", "skipped", "failed")
                showExceptions = true
                showCauses = true
                exceptionFormat = TestExceptionFormat.FULL
            }
        }

        // Kover — per-module coverage verification (module-structure.md §7.7).
        // Floors live in COVERAGE_FLOORS below: each is the module's measured
        // baseline minus 2 points, rounded down — a regression tripwire, not a
        // demand for new tests. A module absent from the map FAILS
        // configuration unless it carries an explicit, intent-carrying entry
        // in NO_COVERAGE_FLOOR_ALLOWLIST (009/F9) — a new module must not
        // silently escape the floors and the aggregate report.
        project.extensions.configure<KoverProjectExtension> {
            currentProject.instrumentation.apply {
                // CRITICAL: restrict instrumentation to OUR classes. Unrestricted,
                // the agent probes every loaded class — including H2's SQL engine,
                // whose ~10^7-visit query loops make ConcurrencyTest's parallel
                // fan-out collapse (24s vs 1.5s uninstrumented, measured 2026-08-15
                // with BOTH the intellij and JaCoCo engines). Coverage is about our
                // code; third-party bytecode gains us nothing.
                includedClasses.add("co.datapipelines.*")
            }
        }

        // Escape hatch for timing-sensitive diagnosis: -Pkover.off runs the
        // tests WITHOUT the coverage agent attached — and skips registering
        // the floor rules and OUR check→koverVerify dependsOn (009/F5): with
        // instrumentation off there is no coverage data, so a registered
        // floor rule fails. The flag previously only worked for bare `test`;
        // lifecycle builds (build/check) failed every floor. NOTE (012/F6,
        // observed on Kover 0.9.9): the Kover plugin wires
        // check→koverVerify ITSELF, so the task still appears in check's
        // graph under the flag — what the flag removes is the floor RULE,
        // which is what would fail. Proven in buildSrc/src/test.
        // Coverage reports and the floor verdict are derived from THIS build's test run, so
        // they are never served from the build cache either (#480). Matched by package, not
        // by task name: koverVerify is a plain task that reads the result of a hidden,
        // @CacheableTask verify task (KoverDoVerifyTask), and the XML, HTML, binary and log
        // reports are cacheable too (Kover 0.9.9). configureEach keeps it lazy.
        project.tasks.configureEach {
            if (javaClass.name.startsWith(KOVER_TASK_PACKAGE)) outputs.cacheIf(UNCACHEABLE_VERDICT) { false }
        }

        val koverOff = project.hasProperty("kover.off")
        if (koverOff) {
            project.extensions.configure<KoverProjectExtension> {
                currentProject.instrumentation.disabledForAll.set(true)
            }
        }
        val coverageFloor = COVERAGE_FLOORS[project.path]
        if (coverageFloor == null && project.path !in NO_COVERAGE_FLOOR_ALLOWLIST) {
            throw GradleException(
                "${project.path} has no entry in COVERAGE_FLOORS (CommonConventionsPlugin): every module " +
                    "gets a line-coverage floor (module-structure.md §7.7). Add the module's measured " +
                    "baseline minus 2% to COVERAGE_FLOORS, or — only if it has no main sources to " +
                    "measure — an intent-carrying entry in NO_COVERAGE_FLOOR_ALLOWLIST.",
            )
        }
        if (!koverOff) {
            coverageFloor?.let { floor ->
                project.extensions.configure<KoverProjectExtension> {
                    reports.verify {
                        rule("line coverage must not drop below the measured baseline minus 2% (§7.7)") {
                            minBound(floor)
                        }
                    }
                }
            }
            project.tasks.named("check").configure { dependsOn("koverVerify") }
        }

        // Dependency locking — STRICT, every configuration (module-structure.md §7.6).
        // Resolution is validated against the committed gradle.lockfile: any drift from
        // the locked versions FAILS the build. Regenerate after a deliberate dependency
        // change with `./gradlew resolveAndLockAll --write-locks` (DEVELOPMENT.md §6.2).
        // STRICT (not DEFAULT) so that a NEW configuration with no recorded lock state
        // is also a failure — silence is exactly what locking exists to prevent.
        project.dependencyLocking {
            lockAllConfigurations()
            lockMode.set(LockMode.STRICT)
        }

        // The documented "lock all configurations in a single build execution" pattern
        // (docs.gradle.org/current/userguide/dependency_locking.html): the built-in
        // `dependencies` task only covers ONE project, so each module registers this
        // and `./gradlew resolveAndLockAll --write-locks` fans out across all of them.
        project.tasks.register("resolveAndLockAll") {
            group = "verification"
            description = "Resolves every resolvable configuration; run with --write-locks to (re)generate gradle.lockfile."
            notCompatibleWithConfigurationCache("Resolves configurations eagerly at execution time")
            doFirst {
                require(project.gradle.startParameter.isWriteDependencyLocks) {
                    "$path must be run with --write-locks; its only purpose is regenerating gradle.lockfile"
                }
            }
            doLast {
                project.configurations
                    .filter { it.isCanBeResolved }
                    .forEach { it.resolve() }
            }
        }

        registerZeroTestGuard(project)
    }

    /**
     * Fails the build when a module produced fewer test result files than it has test
     * source files.
     *
     * This exists because of an observed false green: `:modules:app:test` reported
     * `NO-SOURCE` — Gradle decided there were no test classes even though
     * `compileTestKotlin` had just run — and the build exited 0 having executed ZERO
     * tests. `failOnNoDiscoveredTests` cannot catch that case: the task is skipped
     * before it ever starts, so nothing is there to fail. It has since caught a real
     * false green in the wild during the 2026-08-08 engine A/B.
     *
     * The check is `results < sources`, deliberately **not** `results != sources`:
     * `@Nested` classes and parameterised suites legitimately emit MORE result files
     * than there are `*Test.kt` files. Fewer results than sources means a class was
     * silently dropped — partial loss, which a plain zero-check would wave through.
     *
     * A green build that silently ran no tests is worse than a red one, and reviewing
     * console output is not a control. This is the mechanical control.
     */
    private fun registerZeroTestGuard(project: Project) {
        // Values are resolved at configuration time: the task action must not reach
        // back into the project (configuration-cache safe).
        val testSourceDir =
            project.layout.projectDirectory
                .dir("src/test/kotlin")
                .asFile
        val resultsDir =
            project.layout.buildDirectory
                .dir("test-results/test")
                .get()
                .asFile
        val modulePath = project.path

        val guard =
            project.tasks.register("verifyTestsExecuted") {
                group = "verification"
                description = "Fails if this module produced fewer test result files than it has test sources."
                dependsOn(project.tasks.named("test"))
                // No declared outputs, so Gradle would not cache it today; explicit so that a
                // future output declaration cannot turn this run's count into a cached one (#480).
                outputs.cacheIf(UNCACHEABLE_VERDICT) { false }
                doLast {
                    val sourceCount =
                        testSourceDir
                            .walkTopDown()
                            .count { it.isFile && it.name.endsWith("Test.kt") }
                    if (sourceCount == 0) return@doLast

                    val resultCount =
                        resultsDir
                            .listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }
                            ?.size ?: 0

                    // `<` not `!=`: @Nested / parameterised suites legitimately emit MORE
                    // result files than source files. Fewer means a class silently vanished.
                    if (resultCount < sourceCount) {
                        throw GradleException(
                            "$modulePath produced $resultCount test result file(s) for $sourceCount test " +
                                "source file(s) in $resultsDir. The build would otherwise have reported " +
                                "success while silently skipping tests. " +
                                "A FILTERED run (--tests …) ALWAYS fails this guard, by design — it ran " +
                                "fewer classes than the module has, which is exactly what this counts. " +
                                "That is not a red suite: read the XML in $resultsDir (or run " +
                                "./scripts/test-recount.sh) for the verdict. " +
                                "On an UNFILTERED run: re-run with --rerun-tasks; if it persists, the test " +
                                "task is being skipped as NO-SOURCE, or a test class died without reporting.",
                        )
                    }
                }
            }

        project.tasks.named("check").configure { dependsOn(guard) }
        // Also finalize `test` itself, not just `check`. Running `gradlew :m:test`
        // directly — which is what everyone does while iterating — otherwise skips the
        // guard entirely, so the one command most likely to be trusted mid-change was
        // the one command the control did not cover. `finalizedBy` runs the guard even
        // when the test task fails, which is correct: a task that died without reporting
        // is exactly the case it exists to catch.
        project.tasks.named("test").configure { finalizedBy(guard) }
    }

    private companion object {
        const val JDK_VERSION = 21
        const val KTLINT_VERSION = "1.8.0"
        const val KTLINT_SOURCE_INVENTORY = "ktlintSourceInventory"

        /** The reason Gradle logs (--info) for every task kept out of the build cache (#480). */
        const val UNCACHEABLE_VERDICT =
            "test, coverage and guard verdicts run fresh in every build; the pregate refuses cached test evidence (#480)"

        /**
         * The reason Gradle logs (--info) for every ktlint check task kept out of the build
         * cache (#689): the task's stored output is the last incremental execution's, not a
         * function of its inputs, so a cache hit can name another checkout's files.
         */
        const val UNCACHEABLE_LINT_FINDINGS =
            "ktlint worker outputs stay out of the build cache; stored findings reflect incremental history, not only the inputs (#689)"

        /** Every Kover 0.9.x task class lives under this package (reports, verify, agent, artifact). */
        const val KOVER_TASK_PACKAGE = "kotlinx.kover.gradle.plugin.tasks."

        /**
         * Per-module minimum line-coverage floors (percent), wired into `koverVerify`
         * (module-structure.md §7.7). Each value is the module's measured baseline
         * (first Kover run, 2026-08-15: typesystem 98.5, pipeline-contract 96.9,
         * templates 93.6, datasources 96.6, staging 95.9, auth 97.3, dag 92.2,
         * mcp-server 96.1, web 74.1, app 92.2) minus 2 points, rounded down — floors
         * catch regressions; they do not demand new tests. Raise a floor only when
         * the module's coverage has genuinely improved.
         */
        val COVERAGE_FLOORS: Map<String, Int> =
            mapOf(
                ":modules:typesystem" to 96,
                // #194: measured baseline 100.0 on the module's first Kover run (DagTest moved with Dag.kt), minus 2.
                ":modules:graph" to 98,
                // #985: the module's only Kotlin is JsRenderedEngineFiles (100.0 on the first Kover run), minus 2.
                ":modules:js-rendered" to 98,
                // #868 G1: measured 98.46% line (2026-11-10, lane 868) minus 2, rounded down.
                ":modules:dependency-contract" to 96,
                // #1290 P01a: measured 285/295 lines (96.61%) on the module's first full Kover run, minus 2, floored.
                ":modules:promotion-test-family" to 94,
                // #1284: measured 297/306 lines (97.05%), minus two points and rounded down.
                ":modules:authorization" to 95,
                // #266: measured baseline 97.27 on the module's first Kover run (30 tests), minus 2, floored.
                ":modules:persistence" to 95,
                // #756: measured baseline 90.91 (20/22 lines) on the module's first Kover run (6 tests), minus 2, floored.
                ":modules:log-capture" to 88,
                // 072: measured baseline 95.9 on the module's first Kover run, minus 2, floored.
                ":modules:calculators" to 93,
                // #1247: measured baseline 100.0 (248/248 lines) on the module's first Kover run, minus 2.
                ":modules:locale" to 98,
                // #1347: measured 68/69 lines (98.55%) on the module's first Kover run, minus 2, floored.
                ":modules:styles" to 96,
                // #1347: measured 430/457 lines (94.09%) on the module's first Kover run, minus 2, floored.
                ":modules:components" to 92,
                // #1347: measured 1524/1791 lines (85.09%) on the module's first Kover run, minus 2, floored.
                ":modules:pages" to 83,
                // #1349: measured 1023/1139 lines (89.82%) on the module's first full Kover run, minus 2, floored. The operator
                // entry points (PagesStoreMain, DirectoryWriter, HostCustody) run in a forked JVM holding the custody lock FD.
                // #1350: the module's rigs hand that JVM the test JVM's own Kover agent, so its lines count here.
                ":modules:pages-store" to 87,
                // 7a: measured baseline 91.4 on the module's first Kover run, minus 2, floored.
                ":modules:scripting" to 89,
                ":modules:pipeline-contract" to 94,
                ":modules:templates" to 91,
                ":modules:datasources" to 94,
                ":modules:staging" to 93,
                ":modules:auth" to 95,
                // #9 scheduler lane 1: measured baseline 93.4 on the module's first Kover run, minus 2, floored.
                ":modules:scheduler" to 91,
                // 056: measured baseline 86.1 on the module's first Kover run, minus 2, floored.
                // 083 §D: re-measured at 96.9 after the three JDBC classes here got direct tests —
                // they were exercised only by the WEB module's suite, so this module earned no
                // coverage for its own code and sat at 84.9 against 84, a margin thin enough that
                // the next class added here would have tripped someone else's gate. The structural
                // cause is fixed, so the floor follows the house rule again: baseline minus 2.
                ":modules:application" to 94,
                // #194: Dag.kt (100% covered) moved to graph; the lane measured 90.19 on the module after the move, minus 2
                // (the house rule) — 90 left a 0.19-point margin a CI runner's coverage could fall under (MISTAKES: the race floor).
                ":modules:dag" to 88,
                // #194 lane B: measured baseline 95.71 on the module as delivered (A.1's 91.18 measured the model alone),
                // minus 2, floored. The container suite (the repository and the lifecycle) carries a third of the lines.
                ":modules:parameters" to 93,
                // #10 L1a (dashboard implementation spec §1, §17): 90 until the first measured baseline; the
                // orchestrator sets baseline minus 2 at the merge (the house rule).
                ":modules:visualization" to 94,
                // #785 dp-lake P2: measured baseline 96.03 (339/353) at the pregate of a4dadf111 (54 tests), minus 2, floored.
                ":modules:lake" to 94,
                ":modules:mcp-server" to 94,
                ":modules:web" to 72,
                ":modules:app" to 90,
            )

        /**
         * Modules with NO line-coverage floor, each with its reason — the same
         * intent-carrying allowlist pattern as `.trivyignore` / `osv-scanner.toml`
         * (009/F9). A module absent from [COVERAGE_FLOORS] that is not listed here
         * fails configuration, so the next module (or a renamed one) can never
         * silently escape the floors and the aggregate report.
         */
        val NO_COVERAGE_FLOOR_ALLOWLIST: Set<String> =
            setOf(
                // No main sources of its own — nothing to measure. (2026-08-15)
                ":tests:integration-tests",
                // Same reason as integration-tests, plus: pulling Playwright's browser
                // launch into the Kover-instrumented unit graph would defeat the suite's
                // deliberate separate invocation (module-structure §5.12). (2026-09-03)
                ":tests:browser-tests",
            )
    }
}

/**
 * The repository files every [Test] task declares as inputs (#718): the whole checkout,
 * minus what is not repository content.
 *
 * Why the whole tree and not a list: the inventory at 9fcc1fb08 (lane 718's evidence) found
 * tests across projects reading files outside their own classpath —
 * docs, the Helm chart, compose and env files, scripts, the Dockerfile, the version catalog,
 * the plugin mirror, other modules' Kotlin source as text (a comment-only edit changes no
 * bytecode, so the classpath cannot see it) — and two scanners reading every tracked file.
 * A per-module or per-directory list would need a guard proving each read is declared; the
 * tree has nothing to forget (owner ruling 2026-10-25, over the brief's narrower list). The
 * accepted cost: any edit re-runs every test task a build invokes, by design.
 *
 * [EXCLUDES] mirrors `.gitignore` (what git does not track is not repository content) plus
 * Git's own directory and the wrapper's root `gate.log`. [RepoTestInputsTest] fails when a
 * `.gitignore` entry is added without its mirror here. Two kinds of entry matter beyond speed:
 *  - local data and state: the sample-data work directories hold gigabytes of Parquet,
 *    and the pregate writes its logs inside the checkout while its own build runs;
 *  - secrets: `deploy/secrets.env` and every other secret-shaped file `.gitignore` names
 *    never enter Gradle's task history, not even as a content hash.
 * [REINCLUDES] mirrors the `.gitignore` negations that name tracked content a test reads
 * (`deploy/secrets.env.example`, the committed template — never a secret).
 *
 * The one thing a guard can do with an excluded path without reading it is assert that it does
 * NOT exist (#728): creating `deploy/env/secrets.env.example` after a green run changes no
 * declared input, so the guard stays UP-TO-DATE and the stale verdict stands. [EXISTENCE_ONLY]
 * names such paths (a committed literal list, as [REINCLUDES] is) and [existing] feeds the
 * subset that exists to the input [EXISTENCE_PROPERTY]: names only, never a hash, a size or a
 * timestamp, so a content-only edit of an excluded secret still re-runs nothing.
 * [RepoTestInputsTest] keeps the list in step with the negative-existence assertions the
 * module and integration test sources make. That scan reads source text: it cannot see a path
 * built at runtime, or one relative to a variable directory.
 */
internal object RepoTestInputs {
    /** The input property name Gradle prints for these files in `--info` and in build scans. */
    const val PROPERTY = "repoFilesReadByTests"

    /** Ant patterns relative to the repo root; each line names the `.gitignore` entry it mirrors. */
    val EXCLUDES: List<String> =
        listOf(
            // Git's own store (a directory in the main checkout, a file in a linked worktree).
            ".git",
            ".git/**",
            // build/ and **/build/, buildSrc/build/, .gradle/, buildSrc/.gradle/, .gradle-docker/, .kotlin/, out/
            "**/build/**",
            "**/.gradle/**",
            "**/.gradle-docker/**",
            "**/.kotlin/**",
            "**/out/**",
            // The lander wrapper's root gate.log, plus .gate-logs/, gate-logs/, .pregate-logs/, .tools/
            "gate.log",
            "**/.gate-logs/**",
            "**/gate-logs/**",
            "**/.pregate-logs/**",
            "**/.tools/**",
            // the three sample-data work directories (downloaded sources and built dumps)
            "scripts/sample-data/work/**",
            "scripts/sample-data-trade/work/**",
            "scripts/sample-data-lake/work/**",
            // .claude/* (agent state, lane worktrees), .worktrees/, .kimi-code/, orchestration/
            ".claude/**",
            "**/.worktrees/**",
            "**/.kimi-code/**",
            "**/orchestration/**",
            // .idea/, *.iml, *.ipr, *.iws, .vscode/, *.swp, .DS_Store, .playwright-mcp/, /*.png
            "**/.idea/**",
            "**/*.iml",
            "**/*.ipr",
            "**/*.iws",
            "**/.vscode/**",
            "**/*.swp",
            "**/.DS_Store",
            "**/.playwright-mcp/**",
            "*.png",
            // hs_err_pid*.log, replay_pid*.log, *.hprof, lib/*.jar
            "**/hs_err_pid*.log",
            "**/replay_pid*.log",
            "**/*.hprof",
            "lib/*.jar",
            // secrets: .env, .env.*, *.key, *.pem, *.p8, *.jks, *.p12, *.pfx, *.keystore,
            // *.truststore, credentials.*, secrets.* (deploy/secrets.env among them)
            "**/.env",
            "**/.env.*",
            "**/*.key",
            "**/*.pem",
            "**/*.p8",
            "**/*.jks",
            "**/*.p12",
            "**/*.pfx",
            "**/*.keystore",
            "**/*.truststore",
            "**/credentials.*",
            "**/secrets.*",
        )

    /**
     * Tracked files an exclusion above would hide, as literal repo-relative FILE paths (never
     * patterns: an empty include pattern set matches the whole tree); each mirrors a
     * `.gitignore` negation.
     */
    val REINCLUDES: List<String> = listOf("deploy/secrets.env.example")

    /** The input property name Gradle prints for the existence-only paths. */
    const val EXISTENCE_PROPERTY = "repoPathsCheckedForExistence"

    /**
     * Repo-relative FILE paths a guard asserts ABSENT that an [EXCLUDES] pattern hides; names only.
     * Each must match an exclusion (otherwise the tree input already sees it) and must not be a
     * [REINCLUDES] entry.
     */
    val EXISTENCE_ONLY: List<String> =
        listOf(
            // PostureDefaultsSpecDriftTest: 081 retired it; the committed template is deploy/secrets.env.example.
            "deploy/env/secrets.env.example",
        )

    /**
     * The [EXISTENCE_ONLY] paths that exist right now, as names. A [ValueSource], so the answer is
     * re-asked on every build under the configuration cache instead of frozen when it was stored.
     */
    fun existing(project: Project): Provider<List<String>> =
        project.providers.of(ExistingRepoPaths::class.java) {
            parameters.root.set(project.rootProject.layout.projectDirectory)
            parameters.paths.set(EXISTENCE_ONLY)
        }

    /** Lazy: nothing is walked until Gradle fingerprints the task's inputs. */
    fun files(project: Project): FileCollection {
        val root = project.rootProject.layout.projectDirectory
        return project.files(
            root.asFileTree.matching { exclude(EXCLUDES) },
            REINCLUDES.map { root.file(it) },
        )
    }
}

/**
 * Which of [ExistingRepoPaths.Parameters.paths] exist under [ExistingRepoPaths.Parameters.root].
 * Existence only: no content, size or timestamp is read (#728).
 */
internal abstract class ExistingRepoPaths : ValueSource<List<String>, ExistingRepoPaths.Parameters> {
    interface Parameters : ValueSourceParameters {
        val root: DirectoryProperty
        val paths: ListProperty<String>
    }

    override fun obtain(): List<String> =
        parameters.paths.get().filter {
            parameters.root
                .get()
                .file(it)
                .asFile
                .exists()
        }
}

/** The JUnit Platform's engine service descriptor, one per providing artifact. */
private const val TEST_ENGINE_SERVICE = "META-INF/services/org.junit.platform.engine.TestEngine"

/**
 * Fails a [Test] task whose runtime classpath registers more than one JUnit Platform
 * `TestEngine`.
 *
 * This is the mechanism behind the ONE-TestEngine rule documented on
 * [CommonConventionsPlugin]. That rule previously existed only as a comment plus the
 * absence of one catalog entry — and a comment does not survive someone adding
 * `kotest-runner-junit5` (or `junit-vintage-engine`, or a transitive dependency that
 * drags one in) to a module build file. The A/B that produced the rule measured 2 failed
 * builds in 8 with two engines present, both of them corrupted Gradle test-result state
 * rather than test failures — including one run that reported success having executed
 * ZERO tests. A false green is exactly the failure mode a comment cannot prevent.
 *
 * The check reads the service descriptors actually on the classpath rather than the
 * declared dependency coordinates, so it also catches an engine arriving transitively,
 * which is the case nobody reviews.
 */
private fun assertSingleTestEngine(
    classpath: FileCollection,
    taskPath: String,
) {
    val engines = declaredTestEngines(classpath)
    if (engines.size > 1) {
        throw GradleException(
            buildString {
                append("$taskPath has ${engines.size} JUnit Platform TestEngines on its runtime classpath; ")
                append("exactly one (Jupiter) is allowed.\n")
                engines.forEach { (engine, source) -> append("  - $engine  (from $source)\n") }
                append(
                    "A second engine participates in result reporting while discovering nothing, and has " +
                        "produced truncated Gradle test-result stores here before — a build that reports " +
                        "success having run zero tests. See the CommonConventionsPlugin KDoc. A module that " +
                        "deliberately wants Kotest spec styles gives them their OWN Test task so the two " +
                        "engines never share one task run.",
                )
            },
        )
    }
}

/** Engine implementation class → the classpath entry that registers it. */
private fun declaredTestEngines(classpath: FileCollection): Map<String, String> {
    val found = linkedMapOf<String, String>()

    fun record(
        lines: List<String>,
        source: String,
    ) = lines
        .map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() }
        .forEach { found.putIfAbsent(it, source) }

    classpath.files.forEach { entry ->
        testEngineServiceLines(entry)?.let { record(it, entry.name) }
    }
    return found
}

/** The engine service file's lines in a classpath directory or jar; null when the entry has none. */
private fun testEngineServiceLines(entry: File): List<String>? =
    when {
        entry.isDirectory -> {
            File(entry, TEST_ENGINE_SERVICE)
                .takeIf { it.isFile }
                ?.readLines()
        }

        entry.isFile && entry.name.endsWith(".jar") -> {
            ZipFile(entry).use { jar ->
                jar.getEntry(TEST_ENGINE_SERVICE)?.let { service ->
                    jar.getInputStream(service).bufferedReader().readLines()
                }
            }
        }

        else -> {
            null
        }
    }

/**
 * Where a test JVM's `java.io.tmpdir` lives (#983, DEVELOPMENT.md §9.7). Test JVMs write their
 * temporary files below a root that belongs to ONE checkout, so what a killed run leaves is known
 * by where it is; `scripts/lib/temp-hygiene.sh` empties that root when the next gate or pregate
 * of the checkout starts, after it holds the verification lock.
 *
 * The rule, followed character for character by this object, by `buildSrc/build.gradle.kts` (for
 * buildSrc's own tests, which cannot apply this plugin) and by `temp-hygiene.sh --print-root`:
 *  - base: the real path of `$TMPDIR` when it names an existing absolute directory, else of `/tmp`;
 *  - root: `<base>/dp-test-tmp-<uid>/<key>`, the key being the first 16 hex digits of the
 *    SHA-256 of the UTF-8 real path of the owning checkout;
 *  - a test task's directory: `<root>/<project path, ':' → '/', the root project `_root`>/<task>`;
 *    a TestKit probe's tree sits under `<root>/testkit/`.
 *
 * The owning checkout is the root project's directory, unless [OWNER_ENV] names one: buildSrc's
 * test task hands its TestKit probes the checkout they belong to, so a probe's root is never
 * derived from the probe's own temporary directory.
 *
 * `dp-test-tmp-<uid>` and the root are created mode 0700 and verified before anything is created
 * below them — a real directory, not a link, owned by the current uid, not writable by group or
 * others. A failed check fails the test task with the reason; it never falls back to the shared
 * temp directory. Beside each root, `<key>.checkout` records the checkout's real path, so the
 * sweep can tell a root whose checkout is gone (DEVELOPMENT.md §9.7).
 */
internal object TestTempRoot {
    /** The environment variable that names the owning checkout of a TestKit probe build. */
    const val OWNER_ENV = "DP_TEST_TMP_OWNER_CHECKOUT"

    /** The directory under the temp base that holds every checkout's root, suffixed with the uid. */
    const val PARENT_PREFIX = "dp-test-tmp-"

    /** The suffix of the record file beside a root: `<key>.checkout`. */
    const val RECORD_SUFFIX = ".checkout"

    /** The subtree of a root where TestKit probe builds put their test JVMs' directories. */
    const val TESTKIT_SEGMENT = "testkit"

    private const val KEY_HEX_DIGITS = 16
    private const val FALLBACK_BASE = "/tmp"
    private val PRIVATE = PosixFilePermissions.asFileAttribute(setOf(OWNER_READ, OWNER_WRITE, OWNER_EXECUTE))

    /** The temp base for a `$TMPDIR` value (null or blank when unset). */
    fun base(tmpdir: String?): Path {
        val named = tmpdir?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val chosen = if (named != null && named.isAbsolute && Files.isDirectory(named)) named else Path.of(FALLBACK_BASE)
        return chosen.toRealPath()
    }

    /** The current process's numeric uid. */
    fun uid(): Long = UnixSystem().uid

    /** The checkout key: the first 16 hex digits of the SHA-256 of the checkout's UTF-8 real path. */
    fun key(checkout: Path): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(checkout.toRealPath().toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(KEY_HEX_DIGITS)

    /** `<base>/dp-test-tmp-<uid>`. */
    fun parent(
        base: Path,
        uid: Long,
    ): Path = base.resolve(PARENT_PREFIX + uid)

    /** `<base>/dp-test-tmp-<uid>/<key>`. */
    fun root(
        base: Path,
        uid: Long,
        checkout: Path,
    ): Path = parent(base, uid).resolve(key(checkout))

    /** The directory segment of a Gradle project path: `:modules:web` → `modules/web`, `:` → `_root`. */
    fun segment(projectPath: String): String = if (projectPath == ":") "_root" else projectPath.removePrefix(":").replace(':', '/')

    /**
     * Creates and verifies `dp-test-tmp-<uid>` and the checkout's root, writes the record beside
     * the root, then creates [directory] below the root. Throws [GradleException] with the reason
     * when either directory fails the check; nothing is created below a directory that failed.
     */
    fun prepare(
        base: Path,
        uid: Long,
        checkout: Path,
        directory: Path,
    ) {
        val parent = parent(base, uid)
        val root = root(base, uid, checkout)
        require(directory.startsWith(root)) { "$directory is not below the test temp root $root" }
        ensurePrivateDirectory(parent, uid, "parent")
        ensurePrivateDirectory(root, uid, "root")
        writeRecord(parent, root.fileName.toString(), checkout.toRealPath().toString())
        Files.createDirectories(directory)
    }

    private fun ensurePrivateDirectory(
        directory: Path,
        uid: Long,
        role: String,
    ) {
        try {
            Files.createDirectory(directory, PRIVATE)
        } catch (_: FileAlreadyExistsException) {
            // Verified below whoever created it: a pre-created link or foreign directory is refused.
        }
        val problems = privateDirectoryProblems(directory, uid)
        if (problems.isNotEmpty()) {
            throw GradleException(
                "Refusing the test temp $role $directory: it ${problems.joinToString(" and ")}. Test JVMs never fall " +
                    "back to the shared temp directory (#983, DEVELOPMENT.md §9.7); remove or repair it by hand.",
            )
        }
    }

    /** Why [directory] is not a private directory of [uid]; empty when it is one. */
    fun privateDirectoryProblems(
        directory: Path,
        uid: Long,
    ): List<String> {
        val attributes = Files.readAttributes(directory, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val owner = (Files.getAttribute(directory, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
        return buildList {
            when {
                attributes.isSymbolicLink -> add("is a symbolic link")
                !attributes.isDirectory -> add("is not a directory")
            }
            if (owner != uid) add("is owned by uid $owner, not $uid")
            if (attributes.permissions().any { it == GROUP_WRITE || it == OTHERS_WRITE }) add("is writable by group or others")
        }
    }

    private fun writeRecord(
        parent: Path,
        key: String,
        checkout: String,
    ) {
        val record = parent.resolve(key + RECORD_SUFFIX)
        val content = checkout + "\n"
        val current = if (Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)) Files.readString(record) else null
        if (current == content) return
        val staged = Files.createTempFile(parent, key + RECORD_SUFFIX + ".", ".tmp")
        try {
            Files.writeString(staged, content)
            Files.move(staged, record, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }
    }
}

/**
 * Hands a test JVM `-Djava.io.tmpdir=<its directory>` (#983, [TestTempRoot]). No annotated
 * property: the absolute path is resolved at execution and is not a task input, so a moved
 * checkout or another `$TMPDIR` neither re-runs a test task nor misses the build cache.
 */
private class TestTempDirectory(
    private val rootProjectDirectory: File,
    private val ownerCheckout: Provider<String>,
    private val tmpdir: Provider<String>,
    private val projectSegment: String,
    private val taskName: String,
) : CommandLineArgumentProvider {
    private fun checkout(): Path = ownerCheckout.orNull?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: rootProjectDirectory.toPath()

    private fun segment(): String =
        if (ownerCheckout.orNull.isNullOrBlank()) projectSegment else TestTempRoot.TESTKIT_SEGMENT + "/" + projectSegment

    private fun base(): Path = TestTempRoot.base(tmpdir.orNull)

    private fun directory(): Path =
        TestTempRoot
            .root(base(), TestTempRoot.uid(), checkout())
            .resolve(segment())
            .resolve(taskName)

    /** Creates the directory before the JVM starts (the JVM does not create it). */
    fun prepare() = TestTempRoot.prepare(base(), TestTempRoot.uid(), checkout(), directory())

    override fun asArguments(): Iterable<String> = listOf("-Djava.io.tmpdir=" + directory())
}
