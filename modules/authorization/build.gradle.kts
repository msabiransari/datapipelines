// module-structure.md §5.26 — layer 0, Kotlin and JDK contracts.
plugins { id("datapipelines.common-conventions") }

dependencies {
    testImplementation(libs.json.schema.validator)
    testImplementation(enforcedPlatform(libs.jackson.bom))
}

tasks.register("prepareAuthValidator") {
    group = "verification"
    description = "Writes this checkout's absolute classpath for the offline authorization catalog validator."
    dependsOn(tasks.named("testClasses"))
    val runtimeClasspath = sourceSets["test"].runtimeClasspath
    val classpathFile = layout.buildDirectory.file("auth-validator.classpath")
    outputs.file(classpathFile)
    outputs.upToDateWhen { false }
    doLast {
        classpathFile.get().asFile.writeText(runtimeClasspath.asPath + "\n")
    }
}
