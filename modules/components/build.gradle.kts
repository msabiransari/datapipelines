// module-structure.md §5.29 — layer 2: the DP Pages renderer (#1347). Typed view models, the packaged FreeMarker
// templates, the passive-HTML subset and the bundled logo. Internal edges: `typesystem` (logical types) and `locale`
// (the deployment presentation that sets lang/dir and formats every value). No Spring, no repository, no request.
//
// The templates are checked twice, by the same code:
//   test — over the module's own classes and resources;
//   packagedComponentsTest — over the BUILT JAR, the way a consumer gets it: its own source set, whose classpath
//     holds the archive and never this module's class or resource directories (the locale packaged-catalog pattern).
plugins { id("datapipelines.common-conventions") }

dependencies {
    // `api`: the view models carry Locale's DisplayField and CanonicalValue, and the renderer takes a SitePresentation.
    api(project(":modules:locale"))
    implementation(project(":modules:typesystem"))
    // The dedicated classpath-only Pages renderer configuration (behavior record §10); BOM-managed 2.3.35.
    implementation(libs.freemarker)
    // The production passive-HTML parser (behavior record §8): HTML5 body context, validated tree re-serialized.
    implementation(libs.jsoup)
}

val archive = tasks.named<Jar>("jar")

// ---- the packaged-consumer suite: its own source set and task, after locale's packagedCatalogTest -----------
val packagedComponents: SourceSet =
    sourceSets.create("packagedComponentsTest") {
        java.setSrcDirs(emptyList<Any>())
        resources.setSrcDirs(emptyList<Any>())
        compileClasspath += files(archive)
        runtimeClasspath += files(archive)
    }
configurations[packagedComponents.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[packagedComponents.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())
// The archive's own dependencies (locale, typesystem, FreeMarker, jsoup), without this module's directories.
configurations[packagedComponents.implementationConfigurationName].extendsFrom(configurations.implementation.get())
kotlin.sourceSets.named(packagedComponents.name) { kotlin.setSrcDirs(listOf("src/test/packaged/kotlin")) }

// The suite's own classes are no product code; the conventions exclude only `test` from the reports.
kover {
    currentProject {
        sources { excludedSourceSets.add(packagedComponents.name) }
    }
}

// detekt 1.23's plain `detekt` task reads src/{main,test}/kotlin only.
detekt { source.from("src/test/packaged/kotlin") }

val packagedComponentsTest =
    tasks.register<Test>("packagedComponentsTest") {
        group = "verification"
        description = "Renders from the built JAR, with this module's own directories off the classpath."
        testClassesDirs = packagedComponents.output.classesDirs
        classpath = packagedComponents.runtimeClasspath
        shouldRunAfter(tasks.named("test"))
        val archiveFile = archive.flatMap { it.archiveFile }
        jvmArgumentProviders.add(
            CommandLineArgumentProvider { listOf("-Dcomponents.archive=${archiveFile.get().asFile.path}") },
        )
    }

// The conventions' zero-test guard, for this task: fewer result files than test sources is a false green.
val packagedSources = layout.projectDirectory.dir("src/test/packaged/kotlin").asFile
val packagedResults = layout.buildDirectory.dir("test-results/packagedComponentsTest").get().asFile
val verifyPackagedComponentsTestExecuted =
    tasks.register("verifyPackagedComponentsTestExecuted") {
        group = "verification"
        description = "Fails if packagedComponentsTest produced fewer test result files than src/test/packaged has test sources."
        dependsOn(packagedComponentsTest)
        doLast {
            val sources = packagedSources.walkTopDown().count { it.isFile && it.name.endsWith("Test.kt") }
            val results =
                packagedResults.listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }?.size ?: 0
            if (sources == 0 || results < sources) {
                throw GradleException(
                    ":modules:components:packagedComponentsTest produced $results test result file(s) for $sources test source " +
                        "file(s) in $packagedResults — the packaged-consumer suite did not run.",
                )
            }
        }
    }
packagedComponentsTest.configure { finalizedBy(verifyPackagedComponentsTestExecuted) }
tasks.named("check") { dependsOn(packagedComponentsTest, verifyPackagedComponentsTestExecuted) }
