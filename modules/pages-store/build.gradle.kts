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
    runtimeOnly(libs.postgresql)
    settlementInputs(project(path = ":modules:application", configuration = "settlementResources"))
}

tasks.processResources {
    from(settlementInputs)
}
