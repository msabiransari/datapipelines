// module-structure.md §5.30 — layer 3: the DP Pages domain (#1347). The closed design bodies and their one compiler,
// the shared reader, policy and selection ports, the production route reservations, the Pages-owned presentation and
// text ports, the renderer adapters and the §7 diagnostics. Internal edges: `components` and `styles` (rendering),
// `typesystem` (the strict body decoder), `locale` (the private en-US/UTC formatter until P9), `dependency-contract`
// (DeclaredPin for every resolved pin) and `pipeline-contract` (the trusted context keys and the pipeline grammar).
// Pages owns the JDBC design repository. Application supplies its transaction and admission checks.
//
// pagesApiConsumer — a separate, non-friend source set compiled against the BUILT Pages JAR and Kotlin/JDK alone,
// so a public signature that leaks a component model, a style token or a Locale type fails to compile at the call.
plugins { id("datapipelines.common-conventions") }

dependencies {
    implementation(project(":modules:components"))
    implementation(project(":modules:styles"))
    implementation(project(":modules:typesystem"))
    implementation(project(":modules:locale"))
    implementation(project(":modules:dependency-contract"))
    implementation(project(":modules:pipeline-contract"))
    testImplementation(libs.jsoup) // Inspect the rendered filter options and navigation as decoded HTML attributes.

    // Exercise the version store as the runtime login against the shipped PostgreSQL migrations.
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.postgresql)
}

val archive = tasks.named<Jar>("jar")

// ---- the public-API consumer: compiled against the archive alone -----------------------------------------------
val apiConsumer: SourceSet =
    sourceSets.create("pagesApiConsumer") {
        java.setSrcDirs(emptyList<Any>())
        resources.setSrcDirs(emptyList<Any>())
        compileClasspath = files(archive) + configurations[compileClasspathConfigurationName]
        runtimeClasspath = output + compileClasspath
    }
kotlin.sourceSets.named(apiConsumer.name) { kotlin.setSrcDirs(listOf("src/test/pagesApiConsumer/kotlin")) }

// The Pages tests drive the compiled consumer with their runtime fixtures.
sourceSets.named("test") {
    compileClasspath += apiConsumer.output
    runtimeClasspath += apiConsumer.output
}

// The fixture is no product code; the conventions exclude only `test` from the reports.
kover {
    currentProject {
        sources { excludedSourceSets.add(apiConsumer.name) }
    }
}

// detekt 1.23's plain `detekt` task reads src/{main,test}/kotlin only.
detekt { source.from("src/test/pagesApiConsumer/kotlin") }

val compileApiConsumer = tasks.named("compilePagesApiConsumerKotlin")

// ---- operator-only prepare-mixed distribution: NEVER compiled into main or packaged in pages.jar/bootJar -------
val prepareMixed: SourceSet =
    sourceSets.create("prepareMixed") {
        java.setSrcDirs(emptyList<Any>())
        resources.setSrcDirs(emptyList<Any>())
        compileClasspath = files(archive) + configurations[compileClasspathConfigurationName]
        runtimeClasspath = output + files(archive) + configurations[runtimeClasspathConfigurationName]
    }
kotlin.sourceSets.named(prepareMixed.name) { kotlin.setSrcDirs(listOf("src/prepareMixed/kotlin")) }
configurations[prepareMixed.implementationConfigurationName].extendsFrom(configurations.runtimeClasspath.get())
dependencies {
    add(prepareMixed.implementationConfigurationName, libs.postgresql)
}

val prepareMixedJar =
    tasks.register<Jar>("prepareMixedJar") {
        archiveBaseName.set("pages-prepare-mixed")
        from(prepareMixed.output)
    }

val installPrepareMixedDist =
    tasks.register<Sync>("installPrepareMixedDist") {
        group = "distribution"
        description = "Assembles the operator-only prepare-mixed CLI distribution outside pages.jar and bootJar (#1353)."
        dependsOn(archive, prepareMixedJar)
        into(layout.buildDirectory.dir("install/prepare-mixed"))
        from(archive) { into("lib") }
        from(prepareMixedJar) { into("lib") }
        from(configurations[prepareMixed.runtimeClasspathConfigurationName]) {
            into("lib")
            exclude("**/pages-*.jar")
        }
        from(rootProject.file("deploy/pages/custody.sh")) { into("libexec") }
        from(rootProject.file("deploy/pages/prepare-mixed")) {
            into("bin")
            filePermissions { unix("rwxr-xr-x") }
        }
    }

val pagesPrepareMixedDist =
    configurations.create("pagesPrepareMixedDist") {
        isCanBeConsumed = true
        isCanBeResolved = false
    }

artifacts {
    add(pagesPrepareMixedDist.name, installPrepareMixedDist.map { it.destinationDir }) {
        builtBy(installPrepareMixedDist)
    }
}

sourceSets.named("test") {
    compileClasspath += prepareMixed.output
    runtimeClasspath += prepareMixed.output
}

kover {
    currentProject {
        sources { excludedSourceSets.add(prepareMixed.name) }
    }
}

detekt { source.from("src/prepareMixed/kotlin") }

tasks.named<Test>("test") {
    dependsOn(installPrepareMixedDist)
    inputs.dir(installPrepareMixedDist.map { it.destinationDir })
    doFirst {
        systemProperty("dp.prepareMixed.distDir", installPrepareMixedDist.get().destinationDir.absolutePath)
        systemProperty("dp.pages.jar", archive.get().archiveFile.get().asFile.absolutePath)
    }
}

tasks.named("check") { dependsOn(compileApiConsumer, installPrepareMixedDist) }
