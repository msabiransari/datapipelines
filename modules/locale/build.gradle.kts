// module-structure.md §5.25 — layer 1: the shipped message packs (#1247) and the display rules (#1248) of the
// deployment's presentation locale. The ONLY internal dependency is `typesystem`, for the supported locale tags and the
// project's JSON stack. The module renders nothing and reads no request: a consumer escapes what it returns once.
//
// The packs are checked twice, by the same code (`LocalePacks`):
//   validateLocalePacks — over src/main/resources, before the JAR is packaged; `jar` and `check` depend on it.
//   packagedCatalogTest — over the BUILT JAR, the way a consumer gets it: its own source set, whose classpath
//     holds the archive and never this module's class or resource directories.
plugins { id("datapipelines.common-conventions") }

dependencies {
    // `api`: a DisplayField names a LogicalType.
    api(project(":modules:typesystem"))
}

// A test JVM whose default locale is neither supported tag and formats digits of its own (ar-EG), in a time zone a
// day ahead of most (UTC+14): nothing the module prints may depend on either, and nothing it does may change them.
val foreignDefaults = mapOf("user.language" to "ar", "user.country" to "EG", "user.timezone" to "Pacific/Kiritimati")

tasks.named<Test>("test") { systemProperties(foreignDefaults) }

val packSources = layout.projectDirectory.dir("src/main/resources")
val validateLocalePacks =
    tasks.register<JavaExec>("validateLocalePacks") {
        group = "verification"
        description = "Fails when the manifest or a locale pack in src/main/resources breaks its contract."
        mainClass.set("co.datapipelines.locale.ValidateLocalePacks")
        classpath = sourceSets.main.get().runtimeClasspath
        inputs.dir(packSources).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("packs")
        args(packSources.asFile.path)
    }
val archive = tasks.named<Jar>("jar") { dependsOn(validateLocalePacks) }

// ---- the packaged-consumer suite: its own source set and task, after scripting's breachSuite ---------------
val packagedCatalog: SourceSet =
    sourceSets.create("packagedCatalogTest") {
        java.setSrcDirs(emptyList<Any>())
        resources.setSrcDirs(emptyList<Any>())
        compileClasspath += files(archive)
        runtimeClasspath += files(archive)
    }
configurations[packagedCatalog.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[packagedCatalog.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())
kotlin.sourceSets.named(packagedCatalog.name) { kotlin.setSrcDirs(listOf("src/test/packaged/kotlin")) }

// The suite's own classes are no product code; the conventions exclude only `test` from the reports.
kover {
    currentProject {
        sources { excludedSourceSets.add(packagedCatalog.name) }
    }
}

// detekt 1.23's plain `detekt` task reads src/{main,test}/kotlin only.
detekt { source.from("src/test/packaged/kotlin") }

val packagedCatalogTest =
    tasks.register<Test>("packagedCatalogTest") {
        group = "verification"
        description = "Consumes the built JAR, with this module's own directories off the classpath."
        testClassesDirs = packagedCatalog.output.classesDirs
        classpath = packagedCatalog.runtimeClasspath
        shouldRunAfter(tasks.named("test"))
        systemProperties(foreignDefaults)
        val archiveFile = archive.flatMap { it.archiveFile }
        jvmArgumentProviders.add(
            CommandLineArgumentProvider { listOf("-Dlocale.archive=${archiveFile.get().asFile.path}") },
        )
    }

// The conventions' zero-test guard, for this task: fewer result files than test sources is a false green.
val packagedSources = layout.projectDirectory.dir("src/test/packaged/kotlin").asFile
val packagedResults = layout.buildDirectory.dir("test-results/packagedCatalogTest").get().asFile
val verifyPackagedCatalogTestExecuted =
    tasks.register("verifyPackagedCatalogTestExecuted") {
        group = "verification"
        description = "Fails if packagedCatalogTest produced fewer test result files than src/test/packaged has test sources."
        dependsOn(packagedCatalogTest)
        doLast {
            val sources = packagedSources.walkTopDown().count { it.isFile && it.name.endsWith("Test.kt") }
            val results =
                packagedResults.listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }?.size ?: 0
            if (sources == 0 || results < sources) {
                throw GradleException(
                    ":modules:locale:packagedCatalogTest produced $results test result file(s) for $sources test source " +
                        "file(s) in $packagedResults — the packaged-consumer suite did not run.",
                )
            }
        }
    }
packagedCatalogTest.configure { finalizedBy(verifyPackagedCatalogTestExecuted) }
tasks.named("check") { dependsOn(validateLocalePacks, packagedCatalogTest, verifyPackagedCatalogTestExecuted) }
