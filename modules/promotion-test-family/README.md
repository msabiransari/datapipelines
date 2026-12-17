# `promotion-test-family` (Test-Only)

Test-only Gradle module (`module-structure.md` §5.27, `#1290` P01a) supplying a synthetic rank-7 composite-key
`PromotableFamily` fixture exposed via `META-INF/services/co.datapipelines.dependencies.PromotableExtensionTestSpi`.

- Depends **only** on `:modules:dependency-contract` (Kotlin/JDK only — zero Spring, JDBC, Jackson, or product modules).
- Consumed **only** via `testImplementation` in `:modules:web` and `:tests:integration-tests` (enforced by
  `verifyModuleDependencies`'s `testOnlyModules` set).
- Excluded from `:modules:app:bootJar` and carries zero Flyway migrations.
