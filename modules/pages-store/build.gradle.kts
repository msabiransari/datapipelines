import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult

// An operator can inspect settlement inputs without loading Application or the serving image.
plugins {
    id("datapipelines.common-conventions")
    application
}

application {
    applicationName = "dp-pages-store"
    mainClass.set("co.datapipelines.pages.store.PagesStoreMain")
}

val settlementInputs by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

val pagesStoreDistribution by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}

artifacts {
    add(pagesStoreDistribution.name, tasks.installDist.map { it.destinationDir }) {
        builtBy(tasks.installDist)
    }
}

dependencies {
    implementation(project(":modules:pages"))
    implementation(libs.postgresql)
    implementation(libs.jose4j)
    implementation(libs.json.canonicalization)
    implementation(libs.awssdk.s3) {
        listOf("netty-nio-client", "apache-client", "apache5-client", "aws-crt-client").forEach {
            exclude(group = "software.amazon.awssdk", module = it)
        }
    }
    implementation(libs.awssdk.url.connection.client)
    testImplementation(libs.testcontainers.postgresql)
    // Test only: the application's own peers consume a report that the installed command produced.
    testImplementation(project(":modules:application"))
    testImplementation(libs.spring.boot.starter.jdbc)
    settlementInputs(project(path = ":modules:application", configuration = "settlementResources"))
}

val generateThirdPartyNotices =
    tasks.register<PagesStoreThirdPartyNoticesTask>("generateThirdPartyNotices") {
        coordinates.set(
            providers.provider {
                val graph = configurations["runtimeClasspath"].incoming.resolutionResult
                val unresolved = graph.allDependencies.filterIsInstance<UnresolvedDependencyResult>()
                check(unresolved.isEmpty()) { "Cannot generate operator notices for an unresolved runtime graph: $unresolved" }
                graph.allComponents
                    .mapNotNull { it.id as? ModuleComponentIdentifier }
                    .filter { it.group != project.group.toString() }
                    .map { "${it.group}:${it.module}:${it.version}" }
                    .sorted()
            },
        )
        licenseTexts.set(rootProject.layout.projectDirectory.dir("gradle/licenses"))
        outputDirectory.set(layout.buildDirectory.dir("generated/third-party-notices"))
    }

tasks.processResources {
    from(settlementInputs)
    from(generateThirdPartyNotices) { into("META-INF") }
}

// Only the host acquires the deployment lock. Preserve the original argv and classpath verbatim.
distributions {
    main {
        contents {
            from(generateThirdPartyNotices)
            from(rootProject.file("deploy/pages/custody.sh")) {
                into("libexec")
            }
            from(settlementInputs) {
                into("share")
            }
            from(file("src/main/resources/content-store")) {
                into("share/content-store")
            }
            from(file("src/main/resources/witness/custody-v1")) {
                into("share/witness/custody-v1")
            }
        }
    }
}

listOf(tasks.distTar, tasks.installDist).forEach { taskProvider ->
    taskProvider.configure {
        eachFile {
            if (name == "dp-pages-permit-helper") {
                permissions {
                    unix("rwxr-xr-x")
                }
            }
        }
    }
}

tasks.startScripts {
    val lockSource = rootProject.file("deploy/pages/custody.sh")
    inputs.file(lockSource)
    doLast {
        val invoke = """exec "${'$'}JAVACMD" "${'$'}@""""
        val script = unixScript.readText()
        check(script.lines().count { it == invoke } == 1)
        val guarded =
            """
            exec bash -c '
                set -eu
                source "${'$'}1/libexec/custody.sh"
                shift
                jvm=${'$'}1
                shift
                if [ -n "${'$'}{DP_PAGES_STORE_JVM_TMPDIR:-}" ]; then
                    exec "${'$'}jvm" "-Djava.io.tmpdir=${'$'}DP_PAGES_STORE_JVM_TMPDIR" "${'$'}@"
                fi
                exec "${'$'}jvm" "${'$'}@"
            ' dp-pages-store "${'$'}APP_HOME" "${'$'}JAVACMD" "${'$'}@"
            """.trimIndent()
        unixScript.writeText(script.replace(invoke, guarded))
    }
}

tasks.test {
    dependsOn(tasks.installDist, tasks.distTar)
    inputs.dir(tasks.installDist.map { it.destinationDir })
    inputs.files(tasks.distTar)
}
