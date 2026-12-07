package co.datapipelines.config

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * The §7 rules as data. No Spring context: [ConfigValidator.validate] is pure, so every
 * rule — including the closing rule that the **documented dev setup passes the
 * production checks** — is exercised by feeding a [ConfigSnapshot].
 */
@Suppress("LargeClass") // the §7 rules as one table of cases over one snapshot builder
class ConfigValidatorTest {
    @Test
    fun `provider read timeout zero refuses startup through the full validator`() {
        val report = ConfigValidator.validate(validSnapshot().copy(providerReadTimeoutSeconds = "0"))
        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("datapipelines.auth.oidc.provider-read-timeout-seconds '0'")
    }

    @Test
    fun `provider read timeout above the HTTP millisecond ceiling is refused`() {
        val report = ConfigValidator.validate(validSnapshot().copy(providerReadTimeoutSeconds = "2147484"))
        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("2147483")
        report.violations.single().shouldContain("§3.4")
        ConfigValidator.validate(validSnapshot().copy(providerReadTimeoutSeconds = "2147483")).violations.shouldBeEmpty()
    }

    /** The shared §7 baseline and secret generator ([ConfigSnapshots]) — one copy, two suites. */
    private fun secret(bytes: Int): String = ConfigSnapshots.secret(bytes)

    private fun validSnapshot() = ConfigSnapshots.valid()

    // §7 closing rule — the documented laptop setup must pass the PRODUCTION rules, so a
    // broken local value is fixed at the data, never by weakening the check.
    @Test
    fun `the documented laptop setup passes every production rule`() {
        // configuration.md §6 verbatim in shape: the `local` env under the `development`
        // posture, localhost metadata DB and Redis, passwordless loopback Redis, open theme
        // default, secrets from deploy/secrets.env (openssl rand -base64 32 → 32 bytes each).
        val laptop =
            validSnapshot().copy(
                datasourceUrl = "jdbc:postgresql://localhost:5434/datapipelines",
                redisHost = "localhost",
                redisPassword = "",
                env = "local",
                posture = "development",
                activeProfiles = setOf("development"),
            )

        val report = ConfigValidator.validate(laptop)

        report.violations.shouldBeEmpty()
        report.warnings.shouldBeEmpty()
    }

    @Test
    fun `every missing required key is named in one pass`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    datasourceUrl = null,
                    datasourceUsername = null,
                    datasourcePassword = " ",
                    redisHost = null,
                    jwtSecret = "",
                    dbEncryptionKey = null,
                ),
            )

        // Redis is also passwordless-and-not-loopback here? No: host is null → loopback-ish, no warning.
        report.violations.shouldHaveSize(6)
        report.violations.forEach { it.shouldContain("required") }
    }

    @Test
    fun `jwt secret shorter than 32 decoded bytes is refused`() {
        val report = ConfigValidator.validate(validSnapshot().copy(jwtSecret = secret(31)))

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("datapipelines.jwt.secret")
        report.violations.single().shouldContain("31")
    }

    @Test
    fun `jwt secret that is not base64 is refused`() {
        val report = ConfigValidator.validate(validSnapshot().copy(jwtSecret = "not!base64!"))

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("not valid base64")
    }

    @Test
    fun `db encryption key must decode to exactly 32 bytes`() {
        // The historical dev literal decoded to 28 bytes (configuration.md §6 note) — exactly
        // the value this rule exists to catch.
        val short = ConfigValidator.validate(validSnapshot().copy(dbEncryptionKey = secret(28)))
        short.violations.shouldHaveSize(1)
        short.violations.single().shouldContain("28")

        val long = ConfigValidator.validate(validSnapshot().copy(dbEncryptionKey = secret(33)))
        long.violations.shouldHaveSize(1)

        val malformed = ConfigValidator.validate(validSnapshot().copy(dbEncryptionKey = "%%%"))
        malformed.violations.shouldHaveSize(1)
        malformed.violations.single().shouldContain("not valid base64")
    }

    @Test
    fun `ui theme must match a vendored theme directory when assets exist`() {
        val bad = ConfigValidator.validate(validSnapshot().copy(uiTheme = "dracula"))
        bad.violations.shouldHaveSize(1)
        bad.violations.single().shouldContain("dracula")
        bad.violations.single().shouldContain("saas")

        val empty = ConfigValidator.validate(validSnapshot().copy(uiTheme = " "))
        empty.violations.shouldHaveSize(1)
    }

    /** §3.10 (#598b) — the actively developed window is an integer of at least one day; unset is the binder default. */
    @Test
    fun `ui actively developed days must be an integer of at least one`() {
        listOf("0", "-1", "two", "1.5", " ").forEach { raw ->
            val bad = ConfigValidator.validate(validSnapshot().copy(uiActivelyDevelopedDays = raw))
            bad.violations.shouldHaveSize(1)
            bad.violations.single() shouldContain "datapipelines.ui.actively-developed-days '$raw' must be an integer ≥ 1; §3.10."
        }
        listOf("1", "14", " 30 ", null).forEach { raw ->
            ConfigValidator.validate(validSnapshot().copy(uiActivelyDevelopedDays = raw)).violations.shouldBeEmpty()
        }
    }

    @Test
    fun `ui theme check defers with a warning while no theme assets are vendored (pre-P8)`() {
        val report = ConfigValidator.validate(validSnapshot().copy(vendoredThemes = null))

        report.violations.shouldBeEmpty()
        report.warnings.shouldHaveSize(1)
        report.warnings.single().shouldContain("config.ui_theme_unverifiable")
    }

    @Test
    fun `at least one fully-configured OIDC provider is required`() {
        val none = ConfigValidator.validate(validSnapshot().copy(oidcProviders = emptyList()))
        none.violations.shouldHaveSize(1)
        none.violations.single().shouldContain("oidc.providers")

        val incomplete =
            ConfigValidator.validate(
                validSnapshot().copy(
                    oidcProviders = listOf(OidcProviderSnapshot(name = "okta", clientId = "id", clientSecret = "", issuerUri = "")),
                ),
            )
        incomplete.violations.shouldHaveSize(2)
        incomplete.violations.forEach { it.shouldContain("okta") }
    }

    @Test
    fun `result ttl ordering must be min lte default lte max`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(resultTtlMinSeconds = 60, resultTtlDefaultSeconds = 30, resultTtlMaxSeconds = 3600),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("ttl")
    }

    @Test
    fun `ui theme check defers with a warning while vendored themes set is empty`() {
        val report = ConfigValidator.validate(validSnapshot().copy(vendoredThemes = emptySet()))

        report.violations.shouldBeEmpty()
        report.warnings.shouldHaveSize(1)
        report.warnings.single().shouldContain("config.ui_theme_unverifiable")
    }

    @Test
    fun `a set provisioning-mode is refused BY NAME - RBAC round 1 removed it (D-R11)`() {
        // Ignoring the key would be worse than refusing it: a deployment that still says
        // `auto-per-user` is a deployment expecting a personal workspace per user, and
        // silently giving it something else is how an operator finds out from a user.
        val report = ConfigValidator.validate(validSnapshot().copy(workspacesProvisioningMode = "auto-per-user"))

        report.violations shouldHaveSize 1
        report.violations.single().contains("datapipelines.workspaces.provisioning-mode") shouldBe true
        report.violations.single().contains("REMOVED") shouldBe true
    }

    @Test
    fun `a set open-join is refused BY NAME too - even when it says false`() {
        // `false` is still a deployment that believes in a knob that no longer exists, and
        // the belief is what needs correcting.
        val report = ConfigValidator.validate(validSnapshot().copy(workspacesOpenJoinSet = true))

        report.violations shouldHaveSize 1
        report.violations.single().contains("datapipelines.workspaces.open-join") shouldBe true
    }

    @Test
    fun `a set datapipelines transform key is refused BY NAME - the rename left no alias`() {
        // The properties class binds `datapipelines.script.*`, so without this refusal a
        // stale `transform` key would bind NOTHING and the deployment would silently run on
        // defaults — the budget that quietly isn't there is worse than a refused startup.
        val report = ConfigValidator.validate(validSnapshot().copy(transformLegacyKeysSet = true))

        report.violations shouldHaveSize 1
        report.violations.single().contains("datapipelines.transform.") shouldBe true
        report.violations.single().contains("datapipelines.script.") shouldBe true
        report.violations.single().contains("REMOVED") shouldBe true
    }

    @Test
    fun `the refusal names all nine removed transform keys`() {
        val report = ConfigValidator.validate(validSnapshot().copy(transformLegacyKeysSet = true))

        ScriptRules.REMOVED_TRANSFORM_KEY_SUFFIXES.forEach { suffix ->
            report.violations.single().contains("datapipelines.transform.$suffix") shouldBe true
        }
        ScriptRules.REMOVED_TRANSFORM_KEY_SUFFIXES shouldHaveSize 9
    }

    @Test
    fun `an unset transform key set is clean`() {
        val report = ConfigValidator.validate(validSnapshot())

        report.violations.shouldBeEmpty()
    }

    @Test
    fun `both removed keys are named separately - an operator fixes both in one pass`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(workspacesProvisioningMode = "closed", workspacesOpenJoinSet = true),
            )

        report.violations shouldHaveSize 2
    }

    @Test
    fun `passwordless redis off loopback warns but does not refuse`() {
        val report = ConfigValidator.validate(validSnapshot().copy(redisPassword = ""))

        report.violations.shouldBeEmpty()
        report.warnings.shouldHaveSize(1)
        report.warnings.single().shouldContain("config.redis_no_password")
        report.warnings.single().shouldContain("redis.internal")
    }

    /**
     * §3.3 / 108 §C — the staging budget is PER EXECUTION, so
     * `max-concurrent-executions-per-instance × max-memory-mb` is what the JVM can be asked for.
     *
     * Three cases, because the check has three interesting answers and only one of them is the
     * warning: over the ratio warns, under it is silent, and an unsupplied heap (every other test
     * in this class, and any caller that does not care) skips it entirely. The last one is what
     * keeps this check from adding a second warning to a dozen assertions that count them.
     */
    @Test
    fun `the staging budget pressure warning fires only over the ratio, and only with a heap`() {
        // 100 slots × 1024 MB = 100 GB against a 4 GB heap — 25×, the shipped defaults on a
        // realistic box.
        val over =
            ConfigValidator.validate(
                validSnapshot().copy(
                    executorMaxConcurrentPerInstance = "100",
                    stagingMaxMemoryMb = "1024",
                    maxHeapMb = 4096,
                ),
            )
        over.violations.shouldBeEmpty()
        val warning = over.warnings.single { it.contains("tempdb budget") }
        // All three numbers and the ratio, because an operator who cannot see the arithmetic
        // cannot decide which of the two keys to move.
        warning.shouldContain("max-concurrent-executions-per-instance=100")
        warning.shouldContain("max-memory-mb=1024")
        warning.shouldContain("4096MB max heap")
        warning.shouldContain("25.0×")

        // 4 slots × 256 MB = 1 GB against 4 GB — under 0.8×, silent.
        ConfigValidator
            .validate(
                validSnapshot().copy(
                    executorMaxConcurrentPerInstance = "4",
                    stagingMaxMemoryMb = "256",
                    maxHeapMb = 4096,
                ),
            ).warnings
            .none { it.contains("tempdb budget") } shouldBe true

        // The same over-ratio configuration with NO heap supplied says nothing: the check is a
        // pure function of the snapshot, and a snapshot that did not state a heap has not asked.
        ConfigValidator
            .validate(
                validSnapshot().copy(
                    executorMaxConcurrentPerInstance = "100",
                    stagingMaxMemoryMb = "1024",
                ),
            ).warnings
            .none { it.contains("tempdb budget") } shouldBe true
    }

    // ------------------------------------------------------------------ §3.34 the executor's instance ceiling (#762)

    /** The two dashboards keys a refresh's reservation is sized by, as the environment hands them over. */
    private fun dashboards(
        perRefresh: String = "16",
        perInstance: String = "40",
    ) = mapOf(
        "datapipelines.dashboards.admission.max-executions-per-refresh" to perRefresh,
        "datapipelines.dashboards.admission.max-concurrent-dashboard-executions-per-instance" to perInstance,
    )

    @Test
    fun `omitted dashboard reservation limits still use the binding defaults against the executor ceiling`() {
        listOf(emptyMap(), dashboards().mapValues { null }).forEach { absent ->
            val report = ConfigValidator.validate(validSnapshot().copy(executorMaxConcurrentPerInstance = "3", dashboards = absent))

            report.violations.single().shouldContain("max-executions-per-refresh (16)")
            report.warnings.single().shouldContain("max-concurrent-dashboard-executions-per-instance (40)")
        }
        val allowed = ConfigValidator.validate(validSnapshot().copy(executorMaxConcurrentPerInstance = "20"))
        allowed.violations.shouldBeEmpty()
        allowed.warnings.single().shouldContain("max-concurrent-dashboard-executions-per-instance (40)")
    }

    @Test
    fun `an executor ceiling below max-executions-per-refresh is refused - both keys and both values named`() {
        // Production from 2026-09-18 to 2026-10-28: cap 3 against the default 16, and every 7-source refresh was a 429.
        val report = ConfigValidator.validate(validSnapshot().copy(executorMaxConcurrentPerInstance = "3", dashboards = dashboards()))

        val refusal = report.violations.single()
        refusal.shouldContain("datapipelines.dashboards.admission.max-executions-per-refresh (16)")
        refusal.shouldContain("datapipelines.executor.max-concurrent-executions-per-instance (3)")
        refusal.shouldContain("could never be admitted")
    }

    @Test
    fun `a dashboards execution cap above the executor ceiling boots with ONE warning naming both - production's 40 against 20`() {
        val report = ConfigValidator.validate(validSnapshot().copy(executorMaxConcurrentPerInstance = "20", dashboards = dashboards()))

        report.violations.shouldBeEmpty()
        val warning = report.warnings.single()
        warning.shouldContain("event=config.dashboard_executions_above_executor_ceiling")
        warning.shouldContain("datapipelines.dashboards.admission.max-concurrent-dashboard-executions-per-instance (40)")
        warning.shouldContain("datapipelines.executor.max-concurrent-executions-per-instance (20)")
        warning.shouldContain("Overlapping refreshes can reach the higher dashboard cap")
    }

    @Test
    fun `the shipped defaults - 100, 16 and 40 - and an unset executor key are silent, and the bound is inclusive`() {
        listOf(
            validSnapshot().copy(executorMaxConcurrentPerInstance = "100", dashboards = dashboards()),
            validSnapshot().copy(dashboards = dashboards()), // unset: the documented default (100) is what runs
            validSnapshot().copy(executorMaxConcurrentPerInstance = "16", dashboards = dashboards(perInstance = "16")),
        ).forEach { snapshot ->
            val report = ConfigValidator.validate(snapshot)
            report.violations.shouldBeEmpty()
            report.warnings.shouldBeEmpty()
        }
    }

    @Test
    fun `the deprecated alias's value is the ceiling in effect - and the refusal names the alias`() {
        val report = ConfigValidator.validate(validSnapshot().copy(executorMaxConcurrentGlobal = "10", dashboards = dashboards()))

        report.violations.single().shouldContain("datapipelines.executor.max-concurrent-executions-global (10)")
    }

    @Test
    fun `a dashboards key that does not parse is named once - by its bounds check, never judged against the ceiling`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    executorMaxConcurrentPerInstance = "3",
                    dashboards = dashboards(perRefresh = "lots", perInstance = "2"),
                ),
            )

        report.violations.single().shouldContain("is 'lots'") // and no second line judging 'lots' against the ceiling of 3
        report.warnings.shouldBeEmpty() // 2 is within the ceiling
    }

    @Test
    fun `ConfigSnapshot toString redacts secret fields`() {
        val snapshot =
            ConfigSnapshot(
                datasourceUrl = "jdbc:postgresql://db.internal:5432/dp",
                datasourceUsername = "app",
                datasourcePassword = "super-secret-password",
                redisHost = "redis.internal",
                redisPassword = "redis-secret-123",
                jwtSecret = "jwt-secret-abc",
                dbEncryptionKey = "enc-key-xyz",
                uiTheme = "saas",
                oidcProviders =
                    listOf(
                        OidcProviderSnapshot(
                            name = "google",
                            clientId = "client-123",
                            clientSecret = "oidc-secret-456",
                            issuerUri = "https://accounts.google.com",
                        ),
                    ),
                resultTtlMinSeconds = 60,
                resultTtlDefaultSeconds = 300,
                resultTtlMaxSeconds = 3600,
                bootstrapDatasourcesFile = "/etc/datapipelines/bootstrap-datasources.yml",
                bootstrapExamplesFile = "/etc/datapipelines/examples.json",
                bootstrapAdminEmail = "admin@example.com",
                workspacesProvisioningMode = null,
                activeProfiles = emptySet(),
                vendoredThemes = setOf("saas"),
            )

        val str = snapshot.toString()

        str shouldContain "datasourcePassword=<redacted>"
        str shouldContain "redisPassword=<redacted>"
        str shouldContain "jwtSecret=<redacted>"
        str shouldContain "dbEncryptionKey=<redacted>"
        str shouldContain "datasourceUrl=jdbc:postgresql://db.internal:5432/dp"
        // Paths and the admin address are not secrets, and a §7 log that hides them cannot
        // answer "is bootstrap on?" — the question this snapshot exists to make answerable.
        str shouldContain "bootstrapDatasourcesFile=/etc/datapipelines/bootstrap-datasources.yml"
        str shouldContain "bootstrapExamplesFile=/etc/datapipelines/examples.json"
        str shouldContain "bootstrapAdminEmail=admin@example.com"
    }

    @Test
    fun `OidcProviderSnapshot toString redacts clientSecret`() {
        val provider = OidcProviderSnapshot(name = "okta", clientId = "id", clientSecret = "secret", issuerUri = "https://okta.example.com")

        val str = provider.toString()

        str shouldContain "clientSecret=<redacted>"
        str shouldContain "clientId=id"
        str shouldContain "name=okta"
    }

    // ------------------------------------------------------------------ §3.18 bootstrap

    @Test
    fun `a bootstrap datasources file without a bootstrap admin email names BOTH keys`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    bootstrapDatasourcesFile = "/etc/datapipelines/bootstrap-datasources.yml",
                    bootstrapAdminEmail = null,
                ),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("datapipelines.bootstrap.datasources-file")
        report.violations.single().shouldContain("datapipelines.auth.bootstrap-admin-email")
    }

    @Test
    fun `an empty bootstrap admin email is treated as unset, not as a configured actor`() {
        // application.yml gives the key an empty env default, so "" is the shape a deployment
        // that never set the variable actually presents.
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(bootstrapDatasourcesFile = "/etc/dp/ds.yml", bootstrapAdminEmail = "  "),
            )

        report.violations.shouldHaveSize(1)
    }

    @Test
    fun `both keys set together is clean, and so is either one left unset`() {
        ConfigValidator
            .validate(validSnapshot().copy(bootstrapDatasourcesFile = "/etc/dp/ds.yml", bootstrapAdminEmail = "admin@example.com"))
            .violations
            .shouldBeEmpty()

        // Feature off: no actor needed.
        ConfigValidator.validate(validSnapshot().copy(bootstrapDatasourcesFile = "  ")).violations.shouldBeEmpty()

        // examples-file seeds at first login, under that user's identity — it needs no admin.
        // It DOES need the mode that seeds (below): this pair was asserted clean at
        // `self-serve` until 048/F5, which is precisely the gap that assertion was hiding.
        ConfigValidator
            .validate(
                validSnapshot().copy(
                    bootstrapExamplesFile = "/etc/dp/examples.json",
                    bootstrapAdminEmail = null,
                ),
            ).violations
            .shouldBeEmpty()
    }

    // ------------------------------------------------------------------ §3.18 / §3.17 (048 F5)

    // ------------------------------------------------------------------ §7 (055) promotion target

    @Test
    fun `a promotion target without its key refuses startup, naming both keys`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(promotionTargetBaseUrl = "https://uat.example.com", promotionTargetKeySet = false),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("datapipelines.deployment.promotion.target.base-url")
        report.violations.single().shouldContain("datapipelines.deployment.promotion.target.server-key")
    }

    @Test
    fun `a promotion target WITH its key is clean`() {
        ConfigValidator
            .validate(validSnapshot().copy(promotionTargetBaseUrl = "https://uat.example.com", promotionTargetKeySet = true))
            .violations
            .shouldBeEmpty()
    }

    @Test
    fun `a receiver - a key with no target - is not a violation`() {
        // §10.6: a deployment may hold either half, both, or neither. The receiver half alone
        // is the COMMON case, and the receiver-that-also-authors combination is a WARN that
        // belongs to AuthoringStartupCheck (it needs the repositories), not here.
        listOf(null, "  ").forEach { baseUrl ->
            ConfigValidator
                .validate(validSnapshot().copy(promotionTargetBaseUrl = baseUrl, promotionTargetKeySet = false))
                .violations
                .shouldBeEmpty()
        }
    }

    // ------------------------------------------------------------------ §7 (048 F8) reserved names

    @Test
    fun `an OIDC provider named bootstrap is refused - the name is a system placeholder`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    oidcProviders =
                        listOf(
                            OidcProviderSnapshot(
                                name = "bootstrap",
                                clientId = "id",
                                clientSecret = "secret",
                                issuerUri = "https://idp.example.com",
                            ),
                        ),
                ),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("bootstrap")
        report.violations.single().shouldContain("reserved")
    }

    @Test
    fun `local is reserved on the same grounds, and the reservation ignores case and padding`() {
        listOf("local", "  Bootstrap ", "LOCAL").forEach { name ->
            val report =
                ConfigValidator.validate(
                    validSnapshot().copy(
                        oidcProviders =
                            listOf(
                                OidcProviderSnapshot(
                                    name = name,
                                    clientId = "id",
                                    clientSecret = "secret",
                                    issuerUri = "https://idp.example.com",
                                ),
                            ),
                    ),
                )

            report.violations.shouldHaveSize(1)
            report.violations.single().shouldContain("reserved")
        }
    }

    @Test
    fun `an unconfigured entry named bootstrap is refused too - the squat is the name, not the wiring`() {
        // A blank client-id is otherwise IGNORED (it is how the stock `google` entry binds when
        // its env vars are unset). The reservation is not: the name lands in `users.provider`
        // the moment somebody fills the credentials in.
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    localEnabled = true,
                    oidcProviders = listOf(OidcProviderSnapshot(name = "bootstrap", clientId = "", clientSecret = "", issuerUri = "")),
                ),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("reserved")
    }

    @Test
    fun `system is reserved too - the system service account's whole safety argument is that no identity can link to it`() {
        // auth.md §4.5 / R7: `users.provider = 'system'` marks the non-human actor every
        // promoted row and every scheduled write is stamped with. An OIDC provider named
        // `system` would let a real person's identity land on that row through §4.2's linking
        // step — and the account's only defence against login is that nothing can link to it.
        listOf("system", " System ", "SYSTEM").forEach { name ->
            val report =
                ConfigValidator.validate(
                    validSnapshot().copy(
                        oidcProviders =
                            listOf(
                                OidcProviderSnapshot(
                                    name = name,
                                    clientId = "id",
                                    clientSecret = "secret",
                                    issuerUri = "https://idp.example.com",
                                ),
                            ),
                    ),
                )

            report.violations.shouldHaveSize(1)
            report.violations.single().shouldContain("reserved")
        }
    }

    @Test
    fun `key is reserved - a key's identity is safe only while no external identity can link to it`() {
        // #215 (record §3.3): an `endpoint` or `server` key acts as its own `users` row with
        // `provider = 'key'`, `provider_subject` = the key id — built like the System account so
        // that login is impossible by construction. An OIDC provider named `key` would let an IdP
        // subject equal to a key id land on that row through §4.2's linking step.
        listOf("key", " Key ", "KEY").forEach { name ->
            val report =
                ConfigValidator.validate(
                    validSnapshot().copy(
                        oidcProviders =
                            listOf(
                                OidcProviderSnapshot(
                                    name = name,
                                    clientId = "id",
                                    clientSecret = "secret",
                                    issuerUri = "https://idp.example.com",
                                ),
                            ),
                    ),
                )

            report.violations.shouldHaveSize(1)
            report.violations.single().shouldContain("reserved")
        }
    }

    @Test
    fun `the stock provider names are untouched`() {
        listOf("google", "microsoft", "okta", "bootstrap-idp").forEach { name ->
            ConfigValidator
                .validate(
                    validSnapshot().copy(
                        oidcProviders =
                            listOf(
                                OidcProviderSnapshot(
                                    name = name,
                                    clientId = "id",
                                    clientSecret = "secret",
                                    issuerUri = "https://idp.example.com",
                                ),
                            ),
                    ),
                ).violations
                .shouldBeEmpty()
        }
    }

    // ------------------------------------------------------------------ §3.4 local auth

    @Test
    fun `local accounts enabled with zero OIDC providers is a valid configuration`() {
        val report = ConfigValidator.validate(validSnapshot().copy(oidcProviders = emptyList(), localEnabled = true))

        report.violations.shouldBeEmpty()
    }

    @Test
    fun `a provider entry with a blank client-id is ignored, not a violation`() {
        // The stock application.yml google entry binds exactly this shape when
        // GOOGLE_CLIENT_ID is unset (it now defaults to empty) — a local-accounts
        // deployment must not be refused over a provider it never configured.
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    oidcProviders =
                        listOf(
                            OidcProviderSnapshot(name = "google", clientId = "  ", issuerUri = "https://accounts.google.com"),
                        ),
                    localEnabled = true,
                ),
            )

        report.violations.shouldBeEmpty()
    }

    @Test
    fun `both local seed forms set names both keys`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    localEnabled = true,
                    localBootstrapPasswordSet = true,
                    localBootstrapPasswordHashSet = true,
                    bootstrapAdminEmail = "admin@example.com",
                ),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("datapipelines.auth.local.bootstrap-password")
        report.violations.single().shouldContain("datapipelines.auth.local.bootstrap-password-hash")
    }

    // ------------------------------------------------------------------ §3.19 promotion server-key deprecation (091)

    @Test
    fun `the deprecated promotion server-key is a WARN naming its replacement - not a violation`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(promotionServerKeySet = true),
            )

        report.violations.shouldBeEmpty()
        report.warnings.shouldHaveSize(1)
        report.warnings.single().shouldContain("datapipelines.deployment.promotion.server-key")
        report.warnings.single().shouldContain("server")
    }

    @Test
    fun `the deprecation warning never carries the secret itself`() {
        // The snapshot holds PRESENCE, not the value — this asserts the shape that makes the
        // §7 report safe to log at all: there is no value here to leak.
        val report = ConfigValidator.validate(validSnapshot().copy(promotionServerKeySet = true))

        report.warnings.single().shouldNotContain("=")
    }

    @Test
    fun `a receiver with no configured value warns about nothing`() {
        ConfigValidator.validate(validSnapshot()).warnings.shouldBeEmpty()
    }

    // ------------------------------------------------------------------ §3.2 executor concurrency alias (050/R2)

    @Test
    fun `the deprecated executor alias alone is a WARN naming the new key - not a violation`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(executorMaxConcurrentGlobal = "150"),
            )

        report.violations.shouldBeEmpty()
        report.warnings.shouldHaveSize(1)
        report.warnings.single().shouldContain("max-concurrent-executions-per-instance")
        report.warnings.single().shouldContain("150")
    }

    @Test
    fun `both executor keys set and differing is refused - both keys named`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(executorMaxConcurrentGlobal = "150", executorMaxConcurrentPerInstance = "200"),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("max-concurrent-executions-global (150)")
        report.violations.single().shouldContain("max-concurrent-executions-per-instance (200)")
    }

    @Test
    fun `both executor keys set and equal carries the WARN only - no ambiguity, no refusal`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(executorMaxConcurrentGlobal = "120", executorMaxConcurrentPerInstance = "120"),
            )

        report.violations.shouldBeEmpty()
        report.warnings.shouldHaveSize(1)
    }

    @Test
    fun `the alias with the canonical key at its default is the alias-alone corner - WARN only`() {
        // application.yml pins the canonical key to 100 (the documented default) even when the
        // operator set nothing, so canonical == default reads as "unset". The corner — canonical
        // explicitly set to exactly 100 beside alias 150 — resolves to the alias with the WARN
        // stating the value in effect (documented on checkExecutorConcurrencyAlias).
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(executorMaxConcurrentGlobal = "150", executorMaxConcurrentPerInstance = "100"),
            )

        report.violations.shouldBeEmpty()
        report.warnings.single().shouldContain("(150) is in effect")
    }

    @Test
    fun `an unset ceiling and dialect map is clean - the documented default applies`() {
        ConfigValidator.validate(validSnapshot()).violations.shouldBeEmpty()
    }

    @Test
    fun `a non-positive node-query-timeout-max-seconds is refused, naming the key`() {
        listOf("0", "-1", "not-a-number").forEach { bad ->
            val report = ConfigValidator.validate(validSnapshot().copy(executorNodeQueryTimeoutMaxSeconds = bad))

            report.violations.shouldHaveSize(1)
            report.violations.single().shouldContain("node-query-timeout-max-seconds")
        }
    }

    @Test
    fun `a per-dialect default outside 1 point ceiling is refused, naming the dialect and the ceiling`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    executorNodeQueryTimeoutMaxSeconds = "300",
                    executorNodeQueryTimeoutSecondsByDialect = mapOf("lake" to "301"),
                ),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("node-query-timeout-seconds-by-dialect.lake")
        report.violations.single().shouldContain("300")
    }

    @Test
    fun `a per-dialect default checks against the documented 900 default when no ceiling is set`() {
        ConfigValidator
            .validate(validSnapshot().copy(executorNodeQueryTimeoutSecondsByDialect = mapOf("lake" to "180")))
            .violations
            .shouldBeEmpty()

        val report = ConfigValidator.validate(validSnapshot().copy(executorNodeQueryTimeoutSecondsByDialect = mapOf("lake" to "901")))
        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("900")
    }

    @Test
    fun `a non-numeric or zero per-dialect value is refused`() {
        listOf("0", "-1", "abc").forEach { bad ->
            val report = ConfigValidator.validate(validSnapshot().copy(executorNodeQueryTimeoutSecondsByDialect = mapOf("lake" to bad)))

            report.violations.shouldHaveSize(1)
            report.violations.single().shouldContain("node-query-timeout-seconds-by-dialect.lake")
        }
    }

    @Test
    fun `falsification - removing the ceiling clamp lets a dialect value above 900 through`() {
        // Guards the guard (156 brief): asserts the effective ceiling really is what bounds the
        // dialect check by proving BOTH sides of the boundary at once, at the exact default 900.
        ConfigValidator
            .validate(validSnapshot().copy(executorNodeQueryTimeoutSecondsByDialect = mapOf("lake" to "900")))
            .violations
            .shouldBeEmpty()
        ConfigValidator
            .validate(validSnapshot().copy(executorNodeQueryTimeoutSecondsByDialect = mapOf("lake" to "901")))
            .violations
            .shouldHaveSize(1)
    }

    @Test
    fun `a non-integer executor alias is left to the binder - the §7 check skips it`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(executorMaxConcurrentGlobal = "lots"),
            )

        report.violations.shouldBeEmpty()
        report.warnings.shouldBeEmpty()
    }

    @Test
    fun `a local seed without local enabled is refused`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(localBootstrapPasswordSet = true, bootstrapAdminEmail = "admin@example.com"),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("datapipelines.auth.local.enabled")
    }

    @Test
    fun `a local seed without a bootstrap admin email names BOTH keys`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(localEnabled = true, localBootstrapPasswordHashSet = true, bootstrapAdminEmail = null),
            )

        report.violations.shouldHaveSize(1)
        report.violations.single().shouldContain("datapipelines.auth.local.bootstrap-password-hash")
        report.violations.single().shouldContain("datapipelines.auth.bootstrap-admin-email")
    }

    @Test
    fun `the local lockout bounds must be positive integers`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(localEnabled = true, localLockoutMaxFailures = "0", localLockoutDurationMinutes = "abc"),
            )

        report.violations.shouldHaveSize(2)
        report.violations.forEach { it.shouldContain("lockout") }
    }

    /**
     * §3.19 (#523, R11) — each key of one press: 0, -1 and a word refuse, the largest boots, the largest plus one
     * refuses; each refusal names the key and the range. The largest values are computed from the constants the
     * validator reads, never retyped.
     */
    @Test
    fun `the three promotion plan keys are integers in one to their ceiling`() {
        val keys =
            listOf(
                Triple(
                    "datapipelines.deployment.promotion.max-plan-versions",
                    co.datapipelines.web.config.ReleaseDependencyProperties.MAX_VERSIONS_CEILING,
                ) { raw: String -> validSnapshot().copy(promotionMaxPlanVersions = raw) },
                Triple(
                    "datapipelines.deployment.promotion.plan-deadline-seconds",
                    co.datapipelines.web.config.ReleaseDependencyProperties.MAX_METADATA_TIMEOUT_SECONDS,
                ) { raw: String -> validSnapshot().copy(promotionPlanDeadlineSeconds = raw) },
                Triple(
                    "datapipelines.deployment.promotion.run-budget-seconds",
                    co.datapipelines.web.config.ReleaseDependencyProperties.MAX_METADATA_TIMEOUT_SECONDS,
                ) { raw: String -> validSnapshot().copy(promotionRunBudgetSeconds = raw) },
            )
        keys.forEach { (key, max, snapshot) ->
            listOf("0", "-1", "twenty", (max + 1).toString()).forEach { raw ->
                val report = ConfigValidator.validate(snapshot(raw))
                report.violations.shouldHaveSize(1)
                report.violations.single().shouldContain(key)
                report.violations.single().shouldContain("1..$max")
            }
            ConfigValidator.validate(snapshot(max.toString())).violations.shouldBeEmpty()
            ConfigValidator.validate(snapshot("1")).violations.shouldBeEmpty()
        }
        // The three ceilings, as the constants stand: 100 001, 121 and 121 refuse.
        (co.datapipelines.web.config.ReleaseDependencyProperties.MAX_VERSIONS_CEILING + 1) shouldBe 100_001
        (co.datapipelines.web.config.ReleaseDependencyProperties.MAX_METADATA_TIMEOUT_SECONDS + 1) shouldBe 121
    }

    /**
     * §3.19 (#1168) — `max-target-response-bytes` has its own smallest value: 0, -1, a word, one byte under 1 MiB and
     * one byte over 256 MiB refuse, each naming the key and the range; 1 MiB and 256 MiB boot, and so does the default.
     */
    @Test
    fun `the answer ceiling key is an integer in one MiB to 256 MiB`() {
        val key = "datapipelines.deployment.promotion.max-target-response-bytes"
        val snapshot = { raw: String -> validSnapshot().copy(promotionMaxTargetResponseBytes = raw) }
        listOf("0", "-1", "sixteen", "1048575", "268435457").forEach { raw ->
            val report = ConfigValidator.validate(snapshot(raw))
            withClue(raw) {
                report.violations.shouldHaveSize(1)
                report.violations.single().shouldContain(key)
                report.violations.single().shouldContain("'$raw'")
                report.violations.single().shouldContain("1048576..268435456")
            }
        }
        listOf("1048576", "268435456", "16777216").forEach { raw ->
            withClue(raw) { ConfigValidator.validate(snapshot(raw)).violations.shouldBeEmpty() }
        }
    }

    @Test
    fun `a fully configured local seed passes`() {
        val report =
            ConfigValidator.validate(
                validSnapshot().copy(
                    localEnabled = true,
                    localBootstrapPasswordSet = true,
                    bootstrapAdminEmail = "admin@example.com",
                    localLockoutMaxFailures = "5",
                    localLockoutDurationMinutes = "15",
                ),
            )

        report.violations.shouldBeEmpty()
    }

    @Test
    fun `jdbc host parsing covers ports, failover lists and IPv6`() {
        ConfigValidator.jdbcHost("jdbc:postgresql://db.internal:5432/dp") shouldBe "db.internal"
        ConfigValidator.jdbcHost("jdbc:postgresql://db1:5432,db2:5432/dp?ssl=true") shouldBe "db1"
        ConfigValidator.jdbcHost("jdbc:postgresql://[::1]:5432/dp") shouldBe "::1"
        ConfigValidator.jdbcHost("jdbc:postgresql:///dp") shouldBe null
        ConfigValidator.jdbcHost(null) shouldBe null

        ConfigValidator.isLoopback("localhost") shouldBe true
        ConfigValidator.isLoopback("127.0.0.2") shouldBe true
        ConfigValidator.isLoopback("::1") shouldBe true
        ConfigValidator.isLoopback("10.0.0.8") shouldBe false
        ConfigValidator.isLoopback(null) shouldBe true
    }
}
