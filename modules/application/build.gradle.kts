// module-structure.md §5.10 — the cross-aggregate use-case layer. Sits BELOW `web` and
// `mcp-server` and ABOVE the domain modules: a use case that needs more than one aggregate
// lives here, a single-aggregate one lives with its aggregate (056/R6).
//
// Its §4.2 row allows `templates` and `datasources` as well; they are not declared yet
// because nothing here compiles against them — slice C's import services and promotion
// orchestrator are what will add them. Declared = what is used, per §4.2.
plugins { id("datapipelines.common-conventions") }

dependencies {
    implementation(project(":modules:typesystem"))
    implementation(project(":modules:pages"))
    implementation(project(":modules:pipeline-contract"))
    implementation(project(":modules:dag"))
    implementation(project(":modules:auth"))
    // 068: DatasourceCreateService — the ONE validated registration path REST and MCP share.
    // §4.2's row for this module already allowed `datasources`; it is declared now because
    // something here finally compiles against it (declared = what is used).
    implementation(project(":modules:datasources"))
    // 7b: TemplateEvaluateService — the ONE evaluation path `templates_evaluate` and
    // POST /api/v1/templates/evaluate share (transform-nodes §9.1/§9.2). Templates for the
    // repository and the test runner; scripting for the engine seam the runner drives.
    implementation(project(":modules:templates"))
    implementation(project(":modules:scripting"))
    // #194 lane D: the templates reverse arrow's parameter-set half — TemplateUsage composes
    // the templates scan with ParameterSetTemplatePins (the record's §8.4; the edge was
    // allowed ahead, now that something here compiles against it it is declared).
    implementation(project(":modules:parameters"))
    // #10 L1b: the dashboard validator's pipeline-release port (PipelineReleaseFactsReader) implements a
    // `visualization` interface over the read-only rule this module owns — the edge the root map allowed ahead.
    implementation(project(":modules:visualization"))
    // #868 G1 (dependency-graph record §3.1): application/dependencies — the release family descriptors over the
    // existing DependencySource reads, the snapshot → ReleaseClosure adapter and the REPEATABLE READ planning walk.
    implementation(project(":modules:dependency-contract"))
    // #874 G3 (record §3.1 [R31; F7]): the schedule family's provider reads the scheduler's model through
    // ScheduleRepository.findLiveByIds — the edge the root map allowed ahead, declared now that it is used.
    implementation(project(":modules:scheduler"))

    // #10 L2: RefreshEngine — the dashboard refresh's fan-out, deadlines and non-cancellable end are coroutines
    // (the executor's `execute` is `suspend`). The catalog's existing version, already locked and verified for `dag`.
    implementation(libs.kotlinx.coroutines.core)

    // ExecutionLauncher binds parameters and reserves idempotency keys before the surface
    // starts anything; the reservation store and ExecuteRequest are dag types, the principal
    // is an auth type, and the parameter values are Jackson trees.
    implementation(libs.jackson.module.kotlin)
    // #1358: the settings catalog's strict loader reads config/settings.yml. Already on the runtime classpath, same BOM.
    implementation(libs.jackson.dataformat.yaml)
    implementation(libs.slf4j.api)

    // 074 — the published-endpoint registry and key bindings are JDBC repositories over
    // `published_endpoints` / `endpoint_key_bindings`, the cross-aggregate tables this layer
    // owns (pipelines + keys + workspaces meet in them). Same reason `auth` declares it.
    implementation(libs.spring.boot.starter.jdbc)

    // DEVIATION from §5.13's external-dep list, reported to the orchestrator, and the SAME
    // deviation `auth` §5.7 already carries with the same justification: EndpointMatcher uses
    // Spring's PathPatternParser as a LIBRARY (design §4.1) — it is the URI-template matcher
    // the framework already ships and the one Spring's own mapping uses, so matching a
    // published path here and matching a route there cannot drift. Declared `compileOnly` so
    // this library compiles against those types WITHOUT bundling an embedded server; the
    // running application supplies spring-web via :modules:web (§5.9/§5.10).
    compileOnly(libs.spring.boot.starter.webmvc)

    testImplementation(project(":modules:log-capture"))
    testImplementation(libs.spring.boot.starter.webmvc)
    testImplementation(libs.spring.boot.starter.test)
    // 074 — the endpoint services collaborate with concrete repositories and PipelineService;
    // mockk mocks final classes, which is what lets those units be tested here rather than only
    // through the web module's integration suite (where this module earns no coverage).
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)

    // 083 §D — the three JDBC classes here (PublishedEndpointRepository,
    // EndpointKeyBindingRepository, EndpointServeAudit) were covered only by the WEB module's
    // integration suite, which is why this module sat at 84.9% against an 84 floor. They get a
    // Postgres of their own: every property they carry — a transaction-scoped advisory lock, an
    // ON CONFLICT, a UNIQUE violation mapped to a catalog code, a JSONB ->> comparison — is a
    // statement about Postgres that a mocked JdbcTemplate cannot make. Same fixture shape as
    // every other module's SharedPostgres (DEVELOPMENT.md §9.1); the driver was already on this
    // module's test runtime classpath.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.postgresql)
    // #1239: the issuer key tests read the tokens and public keys that :modules:auth produced.
    testImplementation(libs.nimbus.jose.jwt)

    // #986 (js-rendered F2, brief D2/D10): charts/JsRenderedChartEngine, the ChartEngine port's implementation, loads
    // the engine's files (the module's main resources) as ONE program for the scripting module's trusted-code entry.
    implementation(project(":modules:js-rendered"))
    // #1285 (F02a): pure write admission and settlement values and ports.
    implementation(project(":modules:authorization"))
    // #985 (F1, brief D11): the chart guards under charts/ also read the engine's chart fixtures, Node's emitted results
    // and the invariant checker (its jsRenderedTestData configuration). The isolate binary is test runtime only here too
    // (modules/scripting's comment): without it JavaScript is unavailable and the guards fail, never skip.
    testImplementation(project(path = ":modules:js-rendered", configuration = "jsRenderedTestData"))
    testRuntimeOnly(libs.graalvm.js.isolate.community)
}

// The operator needs the exact v1 SQL, never the Application jar or its enrollment process.
val settlementBundle = layout.buildDirectory.dir("pages-store-settlement")
val stageSettlement by tasks.registering(Sync::class) {
    from("src/main/resources") {
        include("write-settlement/v1/install.sql", "write-settlement/v1/verify.sql", "write-settlement/v1/SHA256SUMS")
    }
    into(settlementBundle)
}
val settlementResources = configurations.create("settlementResources") {
    isCanBeConsumed = true
    isCanBeResolved = false
}
artifacts.add(settlementResources.name, settlementBundle) {
    type = "directory"
    builtBy(stageSettlement)
}

// #1358: config/settings.yml is the release catalog of settings. It is packaged here, once, for the server, the command line
// tools and the offline export, and it renders the marked parts of docs/configuration.md.
val settingsCatalog = rootProject.layout.projectDirectory.file("config/settings.yml")
val settingsManual = rootProject.layout.projectDirectory.file("docs/configuration.md")

tasks.named<ProcessResources>("processResources") {
    from(settingsCatalog) { into("config") }
}

/** Runs the reference tool. It loads the catalog and the manual as files, and starts no application. */
fun JavaExec.settingsReference(
    mode: String,
    output: Provider<RegularFile>,
) {
    mainClass.set("co.datapipelines.application.configuration.SettingsReferenceTool")
    classpath = sourceSets["main"].runtimeClasspath
    inputs.files(settingsCatalog, settingsManual)
    outputs.file(output)
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(mode, settingsCatalog.asFile.path, settingsManual.asFile.path, output.get().asFile.path)
        },
    )
}

// The author's command, and the only task that writes a tracked document. -PsettingsReferenceOutput=<file> writes the
// rendering somewhere else instead.
tasks.register<JavaExec>("generateSettingsReference") {
    group = "documentation"
    description = "Renders config/settings.yml into the marked tables and example lists of docs/configuration.md."
    val elsewhere = providers.gradleProperty("settingsReferenceOutput").map { rootProject.layout.projectDirectory.file(it) }
    settingsReference("generate", elsewhere.orElse(settingsManual))
    outputs.upToDateWhen { false }
}

val checkSettingsReference =
    tasks.register<JavaExec>("checkSettingsReference") {
        group = "verification"
        description = "Fails when docs/configuration.md differs from what config/settings.yml renders. Writes no tracked file."
        settingsReference("check", layout.buildDirectory.file("settings-reference/configuration.md"))
    }

tasks.named("check") { dependsOn(checkSettingsReference) }
