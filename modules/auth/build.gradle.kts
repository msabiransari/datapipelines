// module-structure.md §5.7 — allowed internal deps: typesystem (shared exception base only),
// pipeline-contract (#504b: the SearchNeedle rule), persistence (#266).
plugins { id("datapipelines.common-conventions") }

dependencies {
    implementation(project(":modules:typesystem"))
    // #504b — the shared search-needle rule (SearchNeedle + its typed refusal); UserService.search
    // applies it at the door like every other search-owning service.
    implementation(project(":modules:pipeline-contract"))
    // #266 — the audit log's batching writer (module-structure §5.19); AuditLogger's constructor
    // takes one, so the type is part of this module's API.
    api(project(":modules:persistence"))

    implementation(libs.argon2.jvm)
    // #847 — the library's own binding type (Argon2Library.argon2id_verify takes a JNA Size_t), so
    // SecretHasher can tell a native fault from a wrong password. The jna version argon2-jvm already
    // puts on the runtime classpath; declared here only to compile against it.
    implementation(libs.jna)
    // #834 — the internal session JWT (JwtService): HS256 sign/verify with Nimbus JOSE + JWT, the library the
    // OIDC decoder already uses through Spring Security's OAuth2 JOSE module (one copy on the classpath).
    implementation(libs.nimbus.jose.jwt)
    // Spring Security web/config + OAuth2 client + Jose (auth.md §12.2).
    implementation(libs.spring.boot.starter.security.oauth2.client)
    // #1239 — the OAuth issuer's protocol endpoints: Spring Security's token, authorize, revocation, metadata and key-set
    // filters with this module's own converters, providers and stores behind them (docs/auth.md §12.2).
    implementation(libs.spring.security.oauth2.authorization.server)
    // #1239 — the public suffix list behind the same-site rule of Business browser clients (docs/auth.md §12.2).
    implementation(libs.httpclient5)
    // No BouncyCastle (removed 2026-08-07, security review MEDIUM-6 — see §5.7).
    // Argon2id comes from argon2-jvm; session JWT signing from Nimbus over the JDK providers.
    implementation(libs.spring.boot.starter.jdbc) // user / key / audit repositories
    // 096 §F (review F8): the login limiter's saturation counter. Micrometer-core only —
    // no registry implementation, no actuator; :modules:app supplies the exporting registry
    // and this module falls back to an in-memory one where none exists (AuthConfiguration).
    // Same shape as :modules:dag's ExecutorMetrics, and an existing catalog alias, so no new
    // artifact enters the build.
    implementation(libs.micrometer.core)
    // 137 — the outbound mail adapter of this module's own flows (auth.md §5A.8): the
    // welcome / password-reset mail to the user and the new-user notice to sys-ops. The
    // starter is the JavaMailSender + Jakarta Mail; thymeleaf-spring6 (the engine with
    // SpringEL, not the MVC starter — this is a domain module) renders the text and html
    // parts from resources/templates/mail. Both BOM-managed; no OGNL (see the catalog note).
    implementation(libs.spring.boot.starter.mail)
    // #834: Boot 4's starter keeps the Angus implementation runtime-only; MailSender reads its SMTP
    // exception types, so the same BOM-managed artifact is on the compile classpath too.
    implementation(libs.angus.jakarta.mail)
    implementation(libs.thymeleaf.spring6)

    // DEVIATION from §5.7's external-dep list (reported to orchestrator): the §8.1
    // SecurityConfig / ScopeInterceptor code the spec mandates compiles against Spring
    // MVC (WebMvcConfigurer, HandlerInterceptor) and the Jakarta Servlet API, which the
    // oauth2-client starter does not bring. Declared `compileOnly` so this library
    // compiles against those types WITHOUT bundling an embedded server — the running
    // application supplies Spring MVC + Tomcat at runtime via :modules:web (§5.9/§5.10).
    compileOnly(libs.spring.boot.starter.webmvc)

    // --- Tests -------------------------------------------------------------------
    // #756 — the shared snapshot log capture (module-structure §5.23); test-only, testImplementation alone.
    testImplementation(project(":modules:log-capture"))
    testImplementation(libs.spring.boot.starter.webmvc)
    testImplementation(libs.spring.boot.starter.test)
    // #834: Boot 4 moves TestRestTemplate to spring-boot-resttestclient (the webmvc test starter), which
    // builds on spring-boot-restclient's RestTemplateBuilder. The test application boots without modules/web,
    // so spring-boot-jackson2 supplies the Jackson 2 ObjectMapper AuditLogger takes, as web does in production.
    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.restclient)
    testImplementation(libs.spring.boot.jackson2)
    testImplementation(libs.zxing.core)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    // Postgres driver for the repository + OIDC integration Testcontainers.
    testImplementation(libs.postgresql)
}

// The OIDC integration test drives the browser code-flow with java.net.http and manages
// cookies by hand (the authorization-request + dp_session cookies are Secure, which a
// CookieHandler will not resend over the test's plain-HTTP hops). Setting the `Cookie`
// header directly requires opting it out of the JDK's restricted-header list.
tasks.named<Test>("test") {
    systemProperty("jdk.httpclient.allowRestrictedHeaders", "cookie")
}

// Prints the Argon2id hash for datapipelines.auth.local.bootstrap-password-hash
// (auth.md §5A.2). Reads DATAPIPELINES_SEED_PASSWORD or prompts — never a shell
// argument, which would leak the password into history and the process table.
tasks.register<JavaExec>("hashPassword") {
    group = "application"
    description = "Prints the Argon2id hash of DATAPIPELINES_SEED_PASSWORD (or a prompted password) for the local-admin seed key."
    mainClass.set("co.datapipelines.auth.PasswordHashToolKt")
    classpath = sourceSets["main"].runtimeClasspath
}
