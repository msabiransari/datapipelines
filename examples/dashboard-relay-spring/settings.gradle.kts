// The Kotlin/Spring example relay is a build of its own: it is not a module of the repository's root build,
// and a team that copies this folder has a complete project (docs/dashboard-relay.md section 13).

pluginManagement {
    repositories {
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "dashboard-relay-spring"
