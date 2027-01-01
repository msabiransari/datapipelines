// Module list per module-structure.md §3.
// The foojay resolver lets Gradle auto-provision the JDK 21 toolchain (§7.2)
// on machines whose default JDK is something else.

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "datapipelines"

include(
    ":modules:typesystem",
    ":modules:graph",
    ":modules:js-rendered",
    ":modules:dependency-contract",
    ":modules:promotion-test-family",
    ":modules:authorization",
    ":modules:persistence",
    ":modules:log-capture",
    ":modules:calculators",
    ":modules:locale",
    ":modules:styles",
    ":modules:components",
    ":modules:scripting",
    ":modules:pipeline-contract",
    ":modules:pages",
    ":modules:pages-store",
    ":modules:templates",
    ":modules:datasources",
    ":modules:staging",
    ":modules:dag",
    ":modules:parameters",
    ":modules:visualization",
    ":modules:auth",
    ":modules:scheduler",
    ":modules:lake",
    ":modules:application",
    ":modules:mcp-server",
    ":modules:web",
    ":modules:app",
    ":tests:integration-tests",
    ":tests:browser-tests",
)
