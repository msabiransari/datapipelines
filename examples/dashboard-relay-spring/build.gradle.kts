import org.gradle.api.artifacts.dsl.LockMode

// The Kotlin/Spring example relay: Spring WebFlux on Reactor Netty with Kotlin coroutines, WebClient for the upstream call.
// Every library version comes from Spring Boot's dependency management (one version, named once below),
// except Kotlin's, which follows the Kotlin plugin; the lock file and gradle/verification-metadata.xml pin
// what was resolved. The README's "Dependencies" table says why each one is here.

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    application
}

/**
 * The Spring Boot release the example is built and tested on. Its Spring Framework must stay at 7.0.9 or later:
 * GHSA-j9f9-w8pj-32f8 and GHSA-9qf2-26p9-2q2q affect spring-webflux below it.
 */
val springBootVersion = "4.1.3"

/**
 * The Kotlin plugin's own version. Spring Boot 4.1.3 manages Kotlin 2.3.21, whose plugin is documented for Gradle up
 * to 9.3.0; this build runs on Gradle 9.7.0, so the plugin is 2.4.21 and the Kotlin libraries follow it (the Kotlin
 * BOM below comes after Boot's, so one Kotlin version is resolved).
 */
val kotlinVersion = "2.4.21"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        javaParameters.set(true)
        freeCompilerArgs.add("-Xjsr305=strict")
        allWarningsAsErrors.set(true)
    }
}

application {
    mainClass.set("com.example.dashboardrelay.RelayApplicationKt")
}

dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:$springBootVersion"))
    implementation(platform("org.jetbrains.kotlin:kotlin-bom:$kotlinVersion"))
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    // Kotlin coroutines on Reactor: one request is one coroutine (CoWebFilter, await on Reactor's types).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    testImplementation(platform("org.springframework.boot:spring-boot-dependencies:$springBootVersion"))
    testImplementation(platform("org.jetbrains.kotlin:kotlin-bom:$kotlinVersion"))
    testImplementation("org.springframework.boot:spring-boot-starter-webflux-test")
    // Virtual time for the stream's clocks (runTest), so no test waits a real silence limit.
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Every configuration is locked; a dependency that is not in gradle.lockfile fails the build.
// To change one: ./gradlew -p examples/dashboard-relay-spring dependencies --write-locks
dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

tasks.test {
    useJUnitPlatform()
    // The integration class runs the checking tool (examples/dashboard-relay-check) with Node; a missing Node, tool
    // or openssl fails it. The one skip: -PrelayCheckStandalone=true, for a copy of this folder outside the repository
    // (README, "Tests"); with the tool beside this folder the switch itself fails the class.
    systemProperty("relay.check.dir", rootDir.resolve("../dashboard-relay-check").absolutePath)
    systemProperty("relay.check.standalone", providers.gradleProperty("relayCheckStandalone").orNull == "true")
    // Everything a test writes (records, logs, certificates) goes under build/.
    systemProperty("java.io.tmpdir", layout.buildDirectory.dir("tmp/test-run").get().asFile.absolutePath)
    doFirst { layout.buildDirectory.dir("tmp/test-run").get().asFile.mkdirs() }
    testLogging { events("failed") }
}
