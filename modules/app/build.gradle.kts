import org.gradle.api.DefaultTask
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.springframework.boot.gradle.tasks.bundling.BootJar
import org.springframework.boot.gradle.tasks.run.BootRun
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.zip.ZipFile

// module-structure.md §5.10 — composition and startup validation (§4.2).
// Contains main(), configuration, logback config and the Flyway migrations.
// No domain code.
plugins {
    id("datapipelines.common-conventions")
    alias(libs.plugins.spring.boot)
}

val pagesComponentsArchive =
    configurations.create("pagesComponentsArchive") {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }

val pagesModuleArchive =
    configurations.create("pagesModuleArchive") {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }

dependencies {
    implementation(project(":modules:web"))
    // #1353 A2: archive-only inputs for `generatePagesBuildDigest`; never placed on compile classpath.
    pagesComponentsArchive(project(":modules:components"))
    pagesModuleArchive(project(":modules:pages"))
    // #1135 r4 F3 — the log boundary's TurboFilter (co.datapipelines.logging.IdentityStatementLogFilter) reads the
    // lease's IdentityStatementScope; logging configuration only, no domain code (module-structure §5.10).
    implementation(project(":modules:datasources"))
    // The startup validator uses the shared presentation locale registry.
    implementation(project(":modules:typesystem"))

    implementation(libs.spring.boot.starter)
    implementation(libs.spring.boot.starter.actuator)
    // #708 — Boot's PrometheusMetricsExportAutoConfiguration registers the scrape registry and
    // `/actuator/prometheus` on the management port (observability.md §4.2). Runtime only:
    // nothing compiles against it, and library modules keep micrometer-core (module-structure §5.10).
    runtimeOnly(libs.micrometer.registry.prometheus)
    // Authorized by module-structure.md §5.10: serves the root-level /health,
    // /ready and /info probes (rest-api.md §11, observability.md §6).
    implementation(libs.spring.boot.starter.webmvc)
    // spring-jdbc + spring-tx: `app` owns the metadata `DataSource` (§3.1 rule 4) and, since
    // 056, declares the ONE transaction manager over it (`TransactionConfiguration`), so
    // `DataSourceTransactionManager` and `@EnableTransactionManagement` are COMPILE-time types
    // here. Both already arrived transitively through `web`; declaring the starter is §4.2's
    // "everything used at compile time is listed", and no new artifact enters the build.
    implementation(libs.spring.boot.starter.jdbc)

    // Flyway: this module is the ONLY one that may depend on it (§3.1 rule 2).
    // Spring Boot autoconfigures the migration on startup; flyway-core is a COMPILE dependency
    // only for #1236's `MetadataLoginGuard`, the strategy Boot hands its one `Flyway` to. Since
    // Flyway 10 the Postgres support is a separate artifact; flyway-core alone cannot migrate Postgres.
    // #834: Boot 4 moves Flyway's auto-configuration (and FlywayMigrationStrategy) to spring-boot-flyway,
    // which its starter brings with the JDBC module.
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.database.postgresql)

    // Metadata-DB driver at runtime.
    runtimeOnly(libs.postgresql)

    // #756 — the shared snapshot log capture (module-structure §5.23); test-only, testImplementation alone.
    testImplementation(project(":modules:log-capture"))
    testImplementation(libs.spring.boot.starter.test)
    // #834: Boot 4 test slices are per technology — TestRestTemplate (spring-boot-resttestclient, through the
    // webmvc test starter) and the metrics test switch the smoke tests use (the actuator test starter).
    testImplementation(libs.spring.boot.starter.webmvc.test)
    // TestRestTemplate builds on spring-boot-restclient's RestTemplateBuilder, which no starter here brings.
    testImplementation(libs.spring.boot.restclient)
    testImplementation(libs.spring.boot.starter.actuator.test)
    // The @SpringBootTest smoke test brings its own Postgres and Redis so it is
    // self-contained — it must not depend on deploy/compose.laptop-infra.yml being up.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    // jackson-module-kotlin is NOT pulled by spring-boot-starter-json; the
    // serialization test registers it explicitly to assert the app's real behaviour.
    testImplementation(libs.jackson.module.kotlin)
}

// #1358: the configuration reference checks load the settings catalog from the application module's JAR, and that module's
// shared catalog fixture from its test resources. `app` has no project edge to `application` (module-structure §4.2).
sourceSets["test"].resources.srcDir(rootProject.layout.projectDirectory.dir("modules/application/src/test/resources/configuration"))

tasks.named<Test>("test") {
    inputs
        .files(project(":modules:application").tasks.named("jar"))
        .withPropertyName("settingsCatalogJar")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
}

// Generates META-INF/build-info.properties → the BuildProperties bean that backs
// the `version` field of /health (rest-api.md §11.1) and all of /info
// (observability.md §6.3: version, commit hash, build timestamp).
springBoot {
    buildInfo {
        // Build time is OPT-IN too (#292), for the same reason and one more: the plugin's default
        // is Instant.now() per invocation, so bootBuildInfo and the jar were never up to date and
        // every consumer of this module — its own tests and the whole browser suite — re-ran in
        // the next Gradle invocation. The release build supplies it (app.sh does):
        //     ./gradlew -Pdatapipelines.buildTime=2026-09-28T21:00:00Z :modules:app:bootJar
        // When absent, "time" is EXCLUDED — in spring-boot-gradle-plugin 3.5.x `time` is a
        // Property whose unset value falls back to now, so `time = null` would change nothing —
        // and /info omits `build_time` rather than reporting a time that is not the build's.
        val buildTime = providers.gradleProperty("datapipelines.buildTime").orNull
        if (buildTime == null) {
            excludes.add("time")
        } else {
            runCatching { Instant.parse(buildTime) }.getOrElse {
                throw GradleException("-Pdatapipelines.buildTime must be an ISO-8601 instant; was '$buildTime'")
            }
            properties { time.set(buildTime) }
        }
        properties {
            // Commit hash is OPT-IN via a Gradle property, never read from git by
            // the build itself: shelling out to `git rev-parse` would break builds
            // from a source tarball (no .git), fight the configuration cache, and
            // make every build non-reproducible. CI supplies it explicitly:
            //     ./gradlew -Pdatapipelines.commit=$GITHUB_SHA :modules:app:bootJar
            // When absent, /info omits the field rather than reporting a fake one.
            val commit = providers.gradleProperty("datapipelines.commit").orNull
            if (commit != null) {
                additional.put("commit", commit)
            }
        }
    }
}

val generateThirdPartyNotices = tasks.register<ThirdPartyNoticesTask>("generateThirdPartyNotices") {
    coordinates.set(providers.provider {
        val graph = configurations["productionRuntimeClasspath"].incoming.resolutionResult
        val unresolved = graph.allDependencies.filterIsInstance<UnresolvedDependencyResult>()
        check(unresolved.isEmpty()) { "Cannot generate notices for an unresolved runtime graph: $unresolved" }
        graph.allComponents
            .mapNotNull { it.id as? ModuleComponentIdentifier }
            .filter { it.group != project.group.toString() }
            .map { "${it.group}:${it.module}:${it.version}" }
            // BootJar adds this library outside productionRuntimeClasspath.
            .plus("org.springframework.boot:spring-boot-jarmode-tools:${libs.versions.spring.boot.get()}")
            .sorted()
    })
    mysql.set(providers.gradleProperty("mysql").isPresent)
    oracle.set(providers.gradleProperty("oracle").isPresent)
    // #781: the catalog is the one hand-edited DuckDB version; the licence read checks the ARG and CORE against it.
    duckdbJdbcVersion.set(libs.versions.duckdb.jdbc.get())
    dockerfile.set(rootProject.layout.projectDirectory.file("Dockerfile"))
    duckdbChecksums.set(rootProject.layout.projectDirectory.file("deploy/duckdb-extensions.sha256"))
    licenseTexts.set(rootProject.layout.projectDirectory.dir("gradle/licenses"))
    duckdbClosures.set(rootProject.layout.projectDirectory.dir("deploy/duckdb-extension-ports"))
    outputDirectory.set(layout.buildDirectory.dir("generated/third-party-notices"))
}

@CacheableTask
abstract class PagesBuildDigestTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val componentsJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val pagesJar: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val entries = sortedMapOf<String, ByteArray>()
        collectArchiveEntries("components", componentsJar.get().asFile, entries)
        collectArchiveEntries("pages", pagesJar.get().asFile, entries)
        check(entries.isNotEmpty()) { "Pages build digest archives yielded no entries" }

        val md = MessageDigest.getInstance("SHA-256")
        updateLengthPrefixed(md, "pages-build-digest-v1".toByteArray(Charsets.UTF_8))
        for ((logicalName, bytes) in entries) {
            updateLengthPrefixed(md, logicalName.toByteArray(Charsets.UTF_8))
            md.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(bytes.size.toLong()).array())
            md.update(bytes)
        }
        val hex = HexFormat.of().formatHex(md.digest())
        val outFile = outputDirectory.file("co/datapipelines/pages/build-digest.txt").get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeText("$hex\n", Charsets.UTF_8)
    }

    private fun collectArchiveEntries(
        moduleName: String,
        archive: java.io.File,
        out: MutableMap<String, ByteArray>,
    ) {
        ZipFile(archive).use { zip ->
            val seen = mutableSetOf<String>()
            val enumeration = zip.entries()
            while (enumeration.hasMoreElements()) {
                val entry = enumeration.nextElement()
                if (entry.isDirectory) continue
                val logical = "$moduleName/${entry.name}"
                check(seen.add(logical)) { "Duplicate entry in $moduleName archive: ${entry.name}" }
                out[logical] = zip.getInputStream(entry).use { it.readBytes() }
            }
        }
    }

    private fun updateLengthPrefixed(
        md: MessageDigest,
        bytes: ByteArray,
    ) {
        md.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        md.update(bytes)
    }
}

val generatePagesBuildDigest = tasks.register<PagesBuildDigestTask>("generatePagesBuildDigest") {
    componentsJar.set(layout.file(pagesComponentsArchive.elements.map { it.single().asFile }))
    pagesJar.set(layout.file(pagesModuleArchive.elements.map { it.single().asFile }))
    outputDirectory.set(layout.buildDirectory.dir("generated/pages-build-digest"))
}

tasks.named<ProcessResources>("processResources") {
    from(generateThirdPartyNotices) { into("META-INF") }
    from(generatePagesBuildDigest)
}

// §5.4.1 — `lib/` driver drop-in with no rebuild.
tasks.named<BootJar>("bootJar") {
    archiveFileName.set("datapipelines-app.jar")
    // PropertiesLauncher is the only launcher that honours loader.path.
    // At runtime: java -Dloader.path=lib -jar datapipelines-app.jar
    //         or: LOADER_PATH=/app/lib (the deployment image sets this, absolute: it has no WORKDIR).
    manifest {
        attributes("Main-Class" to "org.springframework.boot.loader.launch.PropertiesLauncher")
    }
}

tasks.named<BootRun>("bootRun") {
    // Dev parity: same drop-in directory, no packaging.
    classpath += files("lib")
}

// -Pmysql / -Poracle add flag-gated drivers to the runtime classpath (datasources
// §4.1/§10.2), and the ONE committed gradle.lockfile must validate both flag states —
// so the drivers are excluded from lock state exactly as modules/datasources already
// does (its comment is the authority). Without this block, `-Pmysql :modules:app:bootJar`
// failed STRICT lock validation: the ignore is per-project and this module resolves the
// driver transitively. Found by 023's demo build (T-mysql-lock), fixed 2026-08-29.
dependencyLocking {
    ignoredDependencies.add("com.oracle.database.jdbc:ojdbc11")
    ignoredDependencies.add("com.mysql:mysql-connector-j")
}
