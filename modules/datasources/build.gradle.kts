import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult

// module-structure.md §5.4 — allowed internal deps: typesystem, persistence (#336: FailureShape
// for the lease's cleanup WARNs; the SQLState walk stays in its one implementation).
plugins { id("datapipelines.common-conventions") }

dependencies {
    implementation(project(":modules:typesystem")) // IngressTypeMapper per dialect
    implementation(project(":modules:persistence")) // FailureShape (#336 D2)

    implementation(libs.hikaricp)
    // DatasourceRepository (§8.1), and — since 056 §E.2 — spring-tx's
    // TransactionSynchronizationManager, which ConnectionLease reads to refuse a customer
    // lease taken inside a metadata transaction. Both arrive with this one starter; no new
    // artifact enters the build.
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.jackson.module.kotlin) // properties_json (de)serialization (§4.10)
    // Bootstrap datasources file (§8A). Same Jackson stack, YAML backend — already on the
    // runtime classpath via spring-boot-starter; declared here because this module now
    // COMPILES against YAMLFactory (module-structure §4.2: no reliance on transitive leakage).
    implementation(libs.jackson.dataformat.yaml)
    // No BouncyCastle (removed 2026-08-07, security review MEDIUM-6 — see §5.4).
    // CredentialEncryptor uses the JDK's SunJCE `AES/GCM/NoPadding` directly.

    // Bundled drivers. Nothing compiles against them — JdbcDrivers resolves them
    // reflectively by class name (datasources.md §10.3).
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.mssql.jdbc)
    runtimeOnly(libs.h2)
    runtimeOnly(libs.duckdb.jdbc)
    runtimeOnly(libs.sqlite.jdbc)

    // §5.4.1 — gated on Gradle project PROPERTIES (Gradle has no profiles).
    // Presence is the switch, not value: `-Poracle=false` still enables it.
    // The flag must be passed to every task that builds the artifact:
    //   ./gradlew -Poracle bootJar   (not `-Poracle build` then a bare bootJar)
    if (project.hasProperty("oracle")) {
        runtimeOnly(libs.ojdbc11)          // OTN-licensed; operator accepts the licence
    }
    if (project.hasProperty("mysql")) {
        runtimeOnly(libs.mysql.connector.j) // GPL + FOSS exception
    }

    // #756 — the shared snapshot log capture (module-structure §5.23); test-only, testImplementation alone.
    testImplementation(project(":modules:log-capture"))
    // Integration tests via Testcontainers (§13.2): real PG / MySQL / MSSQL containers exercise
    // each dialect's adapter, encryption round-trip and type mapping. The bundled drivers
    // (postgresql, mssql-jdbc, h2, …) are already on the test runtime via `runtimeOnly`; the
    // MySQL driver is not bundled by default, so it is added for the test runtime explicitly.
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.mysql)
    testImplementation(libs.testcontainers.mssqlserver)
    testImplementation(libs.postgresql)
    // The SQLite connection-loss tests construct org.sqlite.SQLiteException by type (the
    // production classifier is name-based precisely because main never compiles against a
    // driver); the test runtime already carries the jar via `runtimeOnly` above.
    testImplementation(libs.sqlite.jdbc)
    // Same rule for h2: the R5 F1 tests construct JdbcSQLNonTransientException by type to
    // reproduce the exact closed-connection shape (state 90007) the classifier matches
    // name-based; main never compiles against the driver.
    testImplementation(libs.h2)
    // The 089 §F LAKE connectivity probe's MinIO upload client (same pin and
    // rationale as tests/integration-tests — see the toml note).
    testImplementation(libs.awssdk.s3)
    testImplementation(libs.awssdk.url.connection.client)
    testRuntimeOnly(libs.mysql.connector.j)
}

// Dependency-locking exclusion for the §5.4.1 flag-gated drivers above
// (docs.gradle.org dependency_locking, "Ignoring specific dependencies from the
// lock state"). These artifacts exist on the runtime classpath only under
// -Poracle / -Pmysql, but ONE committed gradle.lockfile must validate BOTH flag
// states: with the driver locked, the default build fails on an unmatched lock
// entry; without it, the flagged build fails on an unlocked extra module. No
// single lockfile can satisfy both, so these two are the build's only ignored
// dependencies. Side effect: mysql-connector-j on the always-present TEST
// runtime classpath is also unvalidated — accepted; its version is still
// held exactly by the catalog's `strictly` driver hold (CommonConventionsPlugin, #834), and every
// other artifact in every configuration stays locked.
dependencyLocking {
    ignoredDependencies.add("com.oracle.database.jdbc:ojdbc11")
    ignoredDependencies.add("com.mysql:mysql-connector-j")
}

// `DialectChecklistDriftTest` reads docs/datasources.md §15 at runtime. Declared as a task
// input so an edit to the checklist re-runs the test on an INCREMENTAL build: without this,
// Gradle served a cached green for a checklist that had lost a row (measured 2026-09-13 —
// the guard only went red under --rerun-tasks). The gate forces every task anyway; this is
// for the developer's targeted run, which is where a stale green does its damage.
tasks.named<Test>("test") {
    inputs
        .file(rootProject.file("docs/datasources.md"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("dialectChecklistSpec")
    // #463 — `ReadOnlyEnforcementSpecDriftTest` reads dag-executor.md §8.2's read-only table the same
    // way, so the same stale-green rule applies to it.
    inputs
        .file(rootProject.file("docs/dag-executor.md"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("readOnlyEnforcementSpec")
}

// #781 — the DuckDB driver version as RESOLVED, packaged beside the code that loads it, so what the
// product states (DuckDbVersion, the site) is what the jar carries — never a typed literal. Read off
// the runtime graph like :modules:app's generateThirdPartyNotices; the catalog is the declaration,
// this is the resolution (STRICT locks make them equal, DuckDbVersionTest proves it).
// #826 — the same file now also carries the H2 and SQLite JDBC drivers' resolved versions (keys "h2"
// and "sqlite_jdbc", mirroring DriverVersions). Since #834 the catalog holds both with a `strictly`
// rich version over the BOM; this generated resolution stays the drift guard's (DriverVersionSpecDriftTest)
// authority for them, so the version the product states is the one the build resolved.
val generateDuckDbVersion =
    tasks.register<WriteProperties>("generateDuckDbVersion") {
        description =
            "Writes the resolved pinned-driver versions (org.duckdb:duckdb_jdbc, com.h2database:h2, " +
                "org.xerial:sqlite-jdbc) for DuckDbVersion and DriverVersions."
        destinationFile.set(layout.buildDirectory.file("generated/duckdb-version/duckdb-version.properties"))
        fun resolvedDriver(group: String, module: String) =
            providers.provider {
                val graph = configurations["runtimeClasspath"].incoming.resolutionResult
                // A refused resolution (a catalog bump before the locks move) surfaces as ITS error,
                // not as "found []": an unresolved edge is not a component.
                graph.allDependencies.filterIsInstance<UnresolvedDependencyResult>().firstOrNull()?.let { throw it.failure }
                val drivers =
                    graph.allComponents
                        .mapNotNull { it.id as? ModuleComponentIdentifier }
                        .filter { it.group == group && it.module == module }
                check(drivers.size == 1) { "runtimeClasspath must resolve exactly one $group:$module, found $drivers" }
                drivers.single().version
            }
        property("jdbc", resolvedDriver("org.duckdb", "duckdb_jdbc"))
        property("h2", resolvedDriver("com.h2database", "h2"))
        property("sqlite_jdbc", resolvedDriver("org.xerial", "sqlite-jdbc"))
    }

tasks.named<ProcessResources>("processResources") {
    from(generateDuckDbVersion) { into("co/datapipelines/datasources") }
}
