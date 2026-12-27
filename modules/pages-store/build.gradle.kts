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

dependencies {
    implementation(project(":modules:pages"))
    implementation(libs.postgresql)
    testImplementation(libs.testcontainers.postgresql)
    settlementInputs(project(path = ":modules:application", configuration = "settlementResources"))
}

tasks.processResources {
    from(settlementInputs)
}

// Only the host acquires the deployment lock. Preserve the original argv and classpath verbatim.
distributions {
    main {
        contents {
            from(rootProject.file("deploy/pages/custody.sh")) {
                into("libexec")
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
                exec "${'$'}@"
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
