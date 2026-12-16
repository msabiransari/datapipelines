// module-structure.md §5.27 — layer 1, TEST-ONLY: depends ONLY on :modules:dependency-contract.
// Supplies the synthetic rank-7 composite-key promotion extension fixture (#1290 P01a A4) discovered on test
// classpaths via ServiceLoader (PromotableExtensionTestSpi).
//
// Test-only by contract: every consumer (:modules:web, :tests:integration-tests) declares it with
// `testImplementation`, never on a production configuration — `verifyModuleDependencies` (root build.gradle.kts,
// testOnlyModules) refuses any non-test edge, and integration tests assert absence from bootJar.
plugins { id("datapipelines.common-conventions") }

dependencies {
    api(project(":modules:dependency-contract"))
}
