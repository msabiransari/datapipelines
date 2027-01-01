package co.datapipelines.config

import co.datapipelines.web.config.DeploymentEnv
import co.datapipelines.web.config.ManagementMfaDecision
import co.datapipelines.web.config.PagesProperties
import co.datapipelines.web.config.PagesStartup
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.Environment
import java.util.Base64

/**
 * Startup configuration validation (configuration.md §7 — the checklist below is that
 * section, no more and no less; §7 is also why this lives in `app`, the composition
 * root that binds every module's keys).
 *
 * A **violation** stops startup: `@PostConstruct` throws, the context fails to refresh,
 * and the log line names every offending key at once so the operator fixes one file,
 * not one key per restart. A **warning** is logged structured and startup continues —
 * passwordless Redis off loopback, the deprecated executor and deployment-name aliases,
 * and a hardened deployment's explicit local-accounts-only acknowledgement (§3.23).
 *
 * The checks are pure functions of a [ConfigSnapshot] so the test suite can drive them
 * without a Spring context — including the §7 closing rule that the *documented dev
 * setup* (configuration.md §6 values) must pass these production rules.
 */
class ConfigValidator(
    private val environment: Environment,
    /** #819 — the container memory limit's input, separate from the heap; injectable for tests. */
    private val containerMemoryLimit: ContainerMemoryLimitSource = CgroupMemoryLimitSource(),
    /** #1363 — whether PostgreSQL holds the activity window. Its deployment text is then neither read nor judged. */
    private val activityManaged: Boolean = false,
) {
    private val log = LoggerFactory.getLogger(ConfigValidator::class.java)
    internal val pagesStartup = PagesStartup(environment)

    @PostConstruct
    fun validateOnStartup() {
        val report = validate(startupSnapshot(environment, activityManaged, containerMemoryLimit, pagesStartup))
        report.warnings.forEach { log.warn(it) }
        report.notices.forEach { log.info(it) }
        if (report.violations.isNotEmpty()) {
            val message =
                buildString {
                    append("Invalid configuration — startup refused (configuration.md §7):")
                    report.violations.forEach { append("\n  - ").append(it) }
                }
            log.error(message)
            throw IllegalStateException(message)
        }
        log.info("Configuration validated ({} checks, configuration.md §7).", CHECK_COUNT)
    }

    @Suppress("LargeClass")
    companion object {
        /**
         * The number the startup line quotes. Hand-maintained — and therefore pinned by
         * `ConfigValidatorCheckCountTest`, which counts the `check*` functions below and
         * fails the build when the two disagree (021/F10: the literal had already drifted
         * once, and a number in a log line has no other reader to notice).
         *
         * 24 until RBAC round 1, which removed THREE checks with the behaviour they read — the
         * provisioning-mode value check, the open-join/mode agreement check and the
         * examples-file/mode cross-key rule — and added one that refuses both removed keys by
         * name. 24 since 137 added the two mail rules (`MailRules`). 25 since 156 added
         * `checkExecutorQueryTimeoutByDialect` (#2). 26 since 188 added
         * `PostureRules.checkHardenedRedisPassword` (#189). 27 since 7b added
         * `checkScriptBounds` (#7 — evaluate ≤ suite, abandon-grace ≥ 1). 29 since 224 added
         * `checkDemoApiKey` and `checkEndpointKeyBudget`. 30 since #194 lane B added
         * `ParametersRules.checkParametersBounds` (§3.30). 31 since #279 added
         * `checkRequestLimits` (§3.31). 32 since #10 L1a added
         * `VisualizationRules.checkVisualizationBounds` (§3.33). 33 since #10 L2 added
         * `DashboardRuntimeRules.checkDashboardRuntimeBounds` (§3.34). 34 since #488 added
         * `RedisRules.checkRedisTimeoutBounds` (§3.1). 35 since #598b added
         * `UiRules.checkUiActivelyDevelopedDays` (§3.10). 36 since the script-node rename added
         * `ScriptRules.checkRemovedTransformKeys` (§3.28 — the removed `datapipelines.transform.*` keys).
         * 37 since #655 added `AuthProviderRules.checkProviderProtocols` (§3.4).
         * 38 since #682 added `AuthProviderRules.checkProviderReadTimeout` (§3.4).
         * 39 since #442b added `SchedulerNotificationRules.checkSchedulerNotifications` (§3.29).
         * 40 since #762 added `DashboardRuntimeRules.checkExecutorCeiling` (§3.34 — the executor's instance ceiling).
         * 44 since #785 added `LakeRules.checkLakeStorage`, `checkLakeRetention`, `checkLakeAdmission` and
         * `checkLakeBounds` (§3.36 — the managed lake, judged only when it is enabled).
         * 45 since #818 added `LakeRules.checkLakeReads` (§3.36 — the managed reads' bounds, record §10 RULING 4).
         * 46 since #786 added `PostureRules.checkHardenedAuthoring` (§3.23 — a hardened deployment does not author).
         * 47 since #325 added `ExecutorRules.checkLifecycleWriteCeiling` (§3.2 — the lifecycle bound under the start wait).
         * 48 since #804 added `LakeRules.checkStagingAdmission` (§3.36 — the DuckDB staging admission keys,
         * judged whether or not the lake is enabled).
         * 49 since #957 added `SchedulerThreadsRules.checkMaintenanceThreads` (§3.29 / §7 — scheduler threads ≥
         * max-concurrent-maintenance + 2 with the lake and the scheduler enabled).
         * 50 since #819 added `ProcessMemoryAdmission.checkProcessMemoryAdmission` (§7 / §3.36 — the process memory
         * sum against the container limit, its two keys judged whether or not the lake is enabled).
         * 51 since #1043 added `EndpointCaptureRules.checkEndpointsCaptureDurations` (§3.22 / §7 — the capture window and
         * detail retention are positive integers whose deadlines are representable).
         * 55 since #1236 added `MetadataDatabaseRules.checkMigrationLogin`, `checkRuntimeLogin` and
         * `checkMetadataHostAliases` (§2 / §7 / §3.26 — the metadata database's two logins and its other host names).
         * 57 since #1237 added `AuthOAuthRules.checkOAuthMfaLimit` and `checkOAuthOrigin` (§3.4 / §7).
         * 58 since #1287 added `ResultRetentionRules.checkResultRetention` (§3.5 / §7).
         * 59 since #1292 added `BusinessRules.checkBusinessEnabled` (§3.37 / §7).
         * 60 since #1293 round 5 added `BusinessRules.checkBusinessTrustedOrigins` (§3.37 / §7, R5-D5).
         * 62 since #1348 added Pages enrollment pin and independent limit validation (§7).
         * 66 since #1363 added `ConfigurationTimerRules.checkConfigurationReconcileSeconds`,
         * `checkConfigurationExpirySeconds`, `checkConfigurationPollSeconds` and `checkConfigurationRetentionSeconds`
         * (§3.38 / §7). The §3.10 activity window is judged only while the deployment owns it.
         * 67 since #1239 added `AuthOAuthRules.checkOAuthProtocolBounds` (§3.4 / §7 — the attempt and code lifetimes
         * and the two protocol budgets, judged whether or not OAuth is enabled).
         * 68 since #1417 added `ManagementMfaRules.checkManagementMfaRequired` (§3.4 / §7 — MFA off only on a local app); the
         * #1239 and #1417 lanes each counted 65 from 64, before the two #1348 checks above were merged in.
         */
        internal const val CHECK_COUNT = 68

        /**
         * `users.provider` values the system writes itself (`UserService.BOOTSTRAP_PROVIDER`,
         * `LOCAL_PROVIDER`, `SYSTEM_PROVIDER`, `KEY_PROVIDER`). An OIDC provider may not be NAMED one of these
         * — see [checkReservedProviderNames].
         *
         * Spelled as literals, not imported: `auth` is not on this module's test compile
         * classpath, and a validator rule reads better as the literal an operator would type.
         * `SystemActorProvisioningIntegrationTest` asserts the row's stored `provider` against
         * `UserService.SYSTEM_PROVIDER`, and `ConfigValidatorTest` asserts this set refuses
         * that same spelling — the two meet at the string, which is the thing that matters.
         */
        private val RESERVED_PROVIDER_NAMES = setOf("bootstrap", "local", "system", "key")

        /** §3.10 — the directory the UI theme is validated against, on the classpath. */
        internal const val THEME_ROOT = "static/vendor/design-system"

        /** configuration.md §3.2's default, so an unset key is judged as what actually runs. */
        private const val DEFAULT_MAX_CONCURRENT_PER_INSTANCE = 100

        /** configuration.md §3.3's default. */
        private const val DEFAULT_STAGING_MAX_MEMORY_MB = 1024L

        /** Above this share of the max heap, the per-execution budget is a promise the JVM cannot keep. */
        private const val STAGING_PRESSURE_RATIO = 0.8

        private const val BYTES_PER_MB = 1024L * 1024L

        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1")

        /** The §7 rules, against a snapshot. Pure — every branch is unit-tested without Spring. */
        internal fun validate(snapshot: ConfigSnapshot): ValidationReport {
            val violations = mutableListOf<String>()
            val warnings = mutableListOf<String>()
            val notices = mutableListOf<String>()
            checkRequiredKeys(snapshot, violations)
            // §2 / §7 (#1236) — the metadata database's two logins and its other host names; their own file.
            MetadataDatabaseRules.judge(snapshot, violations)
            checkSecretStrength(snapshot, violations)
            checkKeyProvider(snapshot, violations)
            checkUiTheme(snapshot, violations, warnings)
            UiRules.checkUiActivelyDevelopedDays(snapshot, violations)
            validateConfigurationTimers(snapshot, violations)
            checkOidcProviders(snapshot, violations)
            // §3.4 (#655) — each provider entry against its protocol, its own file like the mail rules.
            AuthProviderRules.checkProviderProtocols(snapshot, violations)
            AuthProviderRules.checkProviderReadTimeout(snapshot, violations)
            validateResultSettings(snapshot, violations)
            checkEndpointsTimeoutOrdering(snapshot, violations)
            // §3.22 (#1043) — the runtime capture window and detail retention, judged on the raw text.
            EndpointCaptureRules.checkEndpointsCaptureDurations(snapshot, violations)
            DemoApiRules.enforceDemoApiRules(snapshot, violations)
            // §3.23 (075) — the posture rules live in their own file (PostureRules); the
            // CHECK_COUNT guard counts `check*` across both, so moving them cannot hide one.
            PostureRules.checkEnvName(snapshot, violations, warnings)
            PostureRules.checkPosture(snapshot, violations)
            PostureRules.checkPostureProfileAlignment(snapshot, violations)
            PostureRules.checkHardenedPosture(snapshot, violations, warnings)
            PostureRules.checkHardenedRedisPassword(snapshot, violations)
            PostureRules.checkHardenedAuthoring(snapshot, violations)
            checkRemovedWorkspaceKeys(snapshot, violations)
            ScriptRules.checkRemovedTransformKeys(snapshot, violations)
            checkBootstrapActorConfigured(snapshot, violations)
            checkReservedProviderNames(snapshot, violations)
            checkPromotionTarget(snapshot, violations)
            PromotionPlanRules.checkPromotionPlanBounds(snapshot, violations)
            checkPromotionServerKeyDeprecated(snapshot, warnings)
            checkLocalAuth(snapshot, violations)
            AuthOAuthRules.checkOAuthMfaLimit(snapshot, violations)
            AuthOAuthRules.checkOAuthOrigin(snapshot, violations)
            AuthOAuthRules.checkOAuthProtocolBounds(snapshot, violations)
            ManagementMfaRules.checkManagementMfaRequired(snapshot, violations, warnings)
            checkExecutorConcurrencyAlias(snapshot, violations, warnings)
            checkStagingBudgetPressure(snapshot, warnings)
            ExecutorRules.checkExecutorQueryTimeoutByDialect(snapshot, violations)
            checkRedisAuthWarning(snapshot, warnings)
            // §3.1 (#488) — the Redis client bounds, their own file like the request limits.
            RedisRules.checkRedisTimeoutBounds(snapshot, violations)
            // §3.2 (#325) — the lifecycle-write bound under the scheduler's start wait, its own file too.
            ExecutorRules.checkLifecycleWriteCeiling(snapshot, violations)
            OrgSettingsRules.checkOrgSettings(snapshot, violations)
            ScriptRules.checkScriptBounds(snapshot, violations)
            // §3.30 (#194) — the parameter engine's limits, in their own file like the script bounds.
            ParametersRules.checkParametersBounds(snapshot, violations)
            // §3.31 (#279) — the platform's request-body cap, its own file like the script bounds.
            RequestLimitsRules.checkRequestBounds(snapshot, violations)
            // §3.33 (#10) — the dashboard documents' collection bounds, their own file like the parameters' limits.
            VisualizationRules.checkVisualizationBounds(snapshot, violations)
            // §3.34 (#10 L2) — the dashboard runtime's admission, byte and deadline numbers, their own file too.
            DashboardRuntimeRules.checkDashboardRuntimeBounds(snapshot, violations)
            // §3.34 (#762) — and against the executor's instance ceiling, which a refresh reserves its slots from.
            DashboardRuntimeRules.checkExecutorCeiling(snapshot, DEFAULT_MAX_CONCURRENT_PER_INSTANCE, violations, warnings)
            // §3.27 (137) — the mail rules live in their own file (MailRules), like the posture ones.
            MailRules.checkMailShape(snapshot, violations)
            MailRules.checkMailHardened(snapshot, violations)
            // §3.29 (#442b) — scheduler mail needs the transport and the base URL; its own file too.
            SchedulerNotificationRules.checkSchedulerNotifications(snapshot, violations)
            // §3.36 (#785/#804/#957/#819) & §3.37 (#1292) — lake, scheduler maintenance, memory admission, and Business switch.
            validateLakeAndBusiness(snapshot, violations, notices)
            snapshot.pagesAdmission.checkPagesAdmission(violations)
            snapshot.pagesCapabilitiesViolation?.let { violations += it }
            checkPagesLimits(snapshot, violations)
            return ValidationReport(violations, warnings, notices)
        }

        private fun checkPagesLimits(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            violations += snapshot.pagesLimitViolations
        }

        private fun validateLakeAndBusiness(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
            notices: MutableList<String>,
        ) {
            LakeRules.checkStagingAdmission(snapshot, violations)
            LakeRules.checkLakeStorage(snapshot, violations)
            LakeRules.checkLakeRetention(snapshot, violations)
            LakeRules.checkLakeAdmission(snapshot, violations)
            LakeRules.checkLakeBounds(snapshot, violations)
            LakeRules.checkLakeReads(snapshot, violations)
            SchedulerThreadsRules.checkMaintenanceThreads(snapshot, violations)
            ProcessMemoryAdmission.checkProcessMemoryAdmission(snapshot, violations, notices)
            BusinessRules.checkBusinessEnabled(snapshot, violations)
            BusinessRules.checkBusinessTrustedOrigins(snapshot, violations)
        }

        /** §2 — every required key present, all named in one pass. */
        private fun validateResultSettings(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            checkResultTtlOrdering(snapshot, violations)
            ResultRetentionRules.checkResultRetention(snapshot, violations)
        }

        private fun checkRequiredKeys(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            requirePresent(snapshot.datasourceUrl, "spring.datasource.url", "SPRING_DATASOURCE_URL", violations)
            requirePresent(snapshot.datasourceUsername, "spring.datasource.username", "SPRING_DATASOURCE_USERNAME", violations)
            requirePresent(snapshot.datasourcePassword, "spring.datasource.password", "SPRING_DATASOURCE_PASSWORD", violations)
            requirePresent(snapshot.redisHost, "datapipelines.redis.host", "DATAPIPELINES_REDIS_HOST", violations)
            requirePresent(snapshot.jwtSecret, "datapipelines.jwt.secret", "DATAPIPELINES_JWT_SECRET", violations)
            requirePresent(snapshot.dbEncryptionKey, "datapipelines.db.encryption-key", "DATAPIPELINES_DB_ENCRYPTION_KEY", violations)
        }

        /** §7 — secret strength, measured on the DECODED bytes. */
        private fun checkSecretStrength(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            decodedBytes(snapshot.jwtSecret, "datapipelines.jwt.secret", violations)?.let { bytes ->
                if (bytes.size < JWT_SECRET_MIN_BYTES) {
                    violations += "datapipelines.jwt.secret decodes to ${bytes.size} bytes; §7 requires >= $JWT_SECRET_MIN_BYTES."
                }
            }
            decodedBytes(snapshot.dbEncryptionKey, "datapipelines.db.encryption-key", violations)?.let { bytes ->
                if (bytes.size != AES_KEY_BYTES) {
                    violations +=
                        "datapipelines.db.encryption-key decodes to ${bytes.size} bytes; " +
                        "§7 requires exactly $AES_KEY_BYTES (AES-256)."
                }
            }
        }

        /**
         * §7 — the credential key provider and its own settings (datasources.md §7.1;
         * `docs/key-providers.md` is the implementation guide).
         *
         * Two questions, in order: is the selected provider one this build ships, and are that
         * provider's required settings present and well-formed? An unknown name short-circuits —
         * validating `env`'s keys against a deployment that asked for `aws-kms` would report
         * violations the operator cannot act on.
         *
         * For `env` (the default, so this is every deployment that has not opted out): version 1
         * is `datapipelines.db.encryption-key`, already covered by [checkRequiredKeys] and
         * [checkSecretStrength]; this check applies the SAME rules to every additional configured
         * version and settles `encryption-key-current`. Values are never echoed — a violation
         * message reaches the logs.
         *
         * A new provider adds its branch here. That is one of the steps `docs/key-providers.md`
         * §4 enumerates, and it is why [KNOWN_KEY_PROVIDERS] is spelled as literals rather than
         * imported: `datasources` is not on this module's compile classpath (the same reason
         * [RESERVED_PROVIDER_NAMES] is spelled out), and the operator types these strings.
         */
        private fun checkKeyProvider(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            val provider = snapshot.dbKeyProvider?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_KEY_PROVIDER
            if (provider !in KNOWN_KEY_PROVIDERS) {
                violations +=
                    "datapipelines.db.key-provider is '$provider'; this build ships ${KNOWN_KEY_PROVIDERS.sorted()}. " +
                    "Adding one is docs/key-providers.md."
                return
            }
            if (provider != ENV_KEY_PROVIDER) return
            val versions = mutableSetOf(ENV_PRIMARY_KEY_VERSION)
            snapshot.dbEncryptionKeys.forEach { (rawVersion, value) ->
                envRotationKey(rawVersion, value, violations)?.let { versions += it }
            }
            envCurrentVersion(snapshot.dbEncryptionKeyCurrent, versions, violations)
        }

        /**
         * One `datapipelines.db.encryption-keys` entry: its version, or null when the entry is
         * itself a violation. Split out of [checkKeyProvider] rather than nested inside it —
         * `NestedBlockDepth` is a real reader complaint about a validator, and the per-entry
         * rules read as one thing.
         *
         * The helper is deliberately NOT named `check…`: `ConfigValidatorCheckCountTest` counts
         * `check*` declarations against `CHECK_COUNT`, and this is a branch of one rule, not a
         * new §7 rule.
         */
        private fun envRotationKey(
            rawVersion: String,
            value: String,
            violations: MutableList<String>,
        ): Int? {
            val where = "datapipelines.db.encryption-keys.$rawVersion"
            val version = rawVersion.trim().toIntOrNull()
            if (version == null) {
                violations += "$where is not a key version; expected an integer $KEY_VERSION_MIN..$KEY_VERSION_MAX."
                return null
            }
            if (version == ENV_PRIMARY_KEY_VERSION) {
                violations +=
                    "$where redeclares version $ENV_PRIMARY_KEY_VERSION; that version is " +
                    "datapipelines.db.encryption-key and has exactly one spelling."
                return null
            }
            if (version !in KEY_VERSION_MIN..KEY_VERSION_MAX) {
                violations += "$where is version $version, outside $KEY_VERSION_MIN..$KEY_VERSION_MAX."
                return null
            }
            decodedBytes(value, where, violations)?.let { bytes ->
                if (bytes.size != AES_KEY_BYTES) {
                    violations += "$where decodes to ${bytes.size} bytes; §7 requires exactly $AES_KEY_BYTES (AES-256)."
                }
            }
            return version
        }

        /** `datapipelines.db.encryption-key-current`: numeric, and naming a version that exists. */
        private fun envCurrentVersion(
            raw: String?,
            versions: Set<Int>,
            violations: MutableList<String>,
        ) {
            val currentRaw = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val current = currentRaw.toIntOrNull()
            when {
                current == null -> {
                    violations += "datapipelines.db.encryption-key-current is '$currentRaw', not a key version."
                }

                current !in versions -> {
                    violations +=
                        "datapipelines.db.encryption-key-current is $current but no key is configured for that " +
                        "version (configured: ${versions.sorted()})."
                }
            }
        }

        /**
         * §7 — the UI theme names a vendored theme directory. The design-system assets land
         * with P8; until the directory exists there is nothing to validate against, and §3.10's
         * default ('saas') must not fail startup over assets that do not exist yet.
         */
        private fun checkUiTheme(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
            warnings: MutableList<String>,
        ) {
            val theme = snapshot.uiTheme?.trim().orEmpty()
            when {
                theme.isEmpty() -> {
                    violations += "datapipelines.ui.theme is empty; §3.10 requires a vendored theme name."
                }

                snapshot.vendoredThemes.isNullOrEmpty() -> {
                    warnings +=
                        "event=config.ui_theme_unverifiable theme=$theme " +
                        "message=\"vendored design-system assets are not present yet (P8); §7 theme check deferred\""
                }

                theme !in snapshot.vendoredThemes -> {
                    violations +=
                        "datapipelines.ui.theme '$theme' matches no vendored theme directory " +
                        "($THEME_ROOT/$theme); available: ${snapshot.vendoredThemes.sorted()}."
                }
            }
        }

        /**
         * §7 — at least one authentication method: a fully-configured OIDC provider
         * (auth.md §11.1) or local password accounts (§3.4, auth.md §5A).
         *
         * An entry with a blank `client-id` is IGNORED here exactly as at [OidcConfig]
         * (the stock `google` entry binds empty when its env vars are unset) — a typo'd
         * env var degrades one provider to that WARN, while "nothing to log in with at
         * all" stays a refusal. The per-field checks apply only to entries the operator
         * demonstrably meant to configure (a present client-id); the protocol-specific keys
         * (`issuer-uri` for `oidc`, the endpoints for `oauth2`, #655) are
         * [AuthProviderRules.checkProviderProtocols]'.
         */
        private fun checkOidcProviders(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            if (snapshot.oidcProviders.none { it.clientId.isNotBlank() } && !snapshot.localEnabled) {
                violations +=
                    "no authentication method configured: datapipelines.auth.oidc.providers has no fully-configured " +
                    "provider and datapipelines.auth.local.enabled is not true; §7 requires at least one."
            }
            snapshot.oidcProviders.forEach { provider ->
                if (provider.clientId.isBlank()) return@forEach
                val label = provider.name.ifBlank { "<unnamed>" }
                if (provider.clientSecret.isBlank()) violations += "OIDC provider '$label': client-secret is empty."
            }
        }

        /**
         * §7 / §3.4 — local password accounts (auth.md §5A). The seed keys configure the
         * FIRST ADMIN's initial credential only, and the checks keep that narrow:
         *
         *  - both seed forms set → ambiguous — name both keys;
         *  - a seed without `datapipelines.auth.local.enabled` → the operator meant one thing;
         *  - a seed without `datapipelines.auth.bootstrap-admin-email` → the §3.18 pattern:
         *    the credential has no account to land on, so startup refuses naming both keys;
         *  - the lockout bounds must be positive integers.
         *
         * The snapshot carries only PRESENCE flags for the seed values — the plaintext
         * password must never appear in a validation message or a logged snapshot.
         */
        private fun checkLocalAuth(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            if (snapshot.localBootstrapPasswordSet && snapshot.localBootstrapPasswordHashSet) {
                violations +=
                    "datapipelines.auth.local.bootstrap-password and " +
                    "datapipelines.auth.local.bootstrap-password-hash are both set; choose one (§3.4) — " +
                    "the pre-computed hash form is preferred."
            }
            val seedSet = snapshot.localBootstrapPasswordSet || snapshot.localBootstrapPasswordHashSet
            if (seedSet && !snapshot.localEnabled) {
                violations +=
                    "a local bootstrap credential is set but datapipelines.auth.local.enabled is not true (§3.4); " +
                    "set enabled=true or remove the seed."
            }
            if (seedSet && snapshot.bootstrapAdminEmail.isNullOrBlank()) {
                val seedKey =
                    if (snapshot.localBootstrapPasswordHashSet) {
                        "datapipelines.auth.local.bootstrap-password-hash"
                    } else {
                        "datapipelines.auth.local.bootstrap-password"
                    }
                violations +=
                    "$seedKey is set but datapipelines.auth.bootstrap-admin-email is not (§3.4): " +
                    "the seeded credential lands on that user's account. Set both keys, or neither."
            }
            checkLocalLockoutBounds(snapshot, violations)
        }

        /** §7 / §3.4 — the lockout bounds must be positive integers (raw strings, named violations). */
        private fun checkLocalLockoutBounds(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            snapshot.localLockoutMaxFailures?.let { raw ->
                val parsed = raw.trim().toIntOrNull()
                if (parsed == null || parsed < 1) {
                    violations += "datapipelines.auth.local.lockout.max-failures '$raw' is not a positive integer (§3.4)."
                }
            }
            snapshot.localLockoutDurationMinutes?.let { raw ->
                val parsed = raw.trim().toLongOrNull()
                if (parsed == null || parsed < 1) {
                    violations += "datapipelines.auth.local.lockout.duration-minutes '$raw' is not a positive integer (§3.4)."
                }
            }
        }

        /** §7 — the result-TTL ordering. */
        private fun checkResultTtlOrdering(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            val min = snapshot.resultTtlMinSeconds
            val default = snapshot.resultTtlDefaultSeconds
            val max = snapshot.resultTtlMaxSeconds
            if (min == null || default == null || max == null) {
                violations += "datapipelines.result.ttl-{min,default,max}-seconds must all be set (§7 ordering check)."
            } else if (!(min <= default && default <= max)) {
                violations +=
                    "datapipelines.result TTLs out of order: ttl-min-seconds ($min) <= ttl-default-seconds ($default) " +
                    "<= ttl-max-seconds ($max) must hold (§7)."
            }
        }

        /**
         * §7 — `datapipelines.endpoints` timeout ordering, the §5.5 clamp's own bounds.
         *
         * The same shape as [checkResultTtlOrdering], and it exists for the same reason: the
         * `EndpointsProperties` `init` block already refuses an out-of-order triple, but that
         * fires as a binder failure naming a Kotlin class. This names the KEYS, in the one
         * report the operator reads, alongside every other §7 violation.
         *
         * A missing value is NOT a violation here: application.yml always supplies all three,
         * and unlike the result TTLs (which the executor reads directly) an absent key binds to
         * the documented default. Only a value that is present and out of order is refused.
         */
        private fun checkEndpointsTimeoutOrdering(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            val min = snapshot.endpointsTimeoutMinSeconds ?: return
            val default = snapshot.endpointsTimeoutDefaultSeconds ?: return
            val max = snapshot.endpointsTimeoutMaxSeconds ?: return
            if (min < 1) {
                violations += "datapipelines.endpoints.timeout-min-seconds ($min) must be >= 1 (§7)."
            }
            if (!(min <= default && default <= max)) {
                violations +=
                    "datapipelines.endpoints timeouts out of order: timeout-min-seconds ($min) <= " +
                    "timeout-default-seconds ($default) <= timeout-max-seconds ($max) must hold (§7)."
            }
        }

        /**
         * §7 / §3.17 — the keys RBAC round 1 REMOVED, refused BY NAME.
         *
         * `provisioning-mode` and `open-join` are gone: workspaces are created by super admins
         * and the out-of-the-box workspace is `demo` (D-R11). Ignoring a set key would be worse
         * than refusing it — a deployment that still says `auto-per-user` is a deployment
         * expecting a personal workspace per user, and silently giving it something else is how
         * an operator finds out from a user. So startup names the key, says it was removed, and
         * says what replaced it.
         *
         * This is the same rule the removed `checkWorkspacesOpenJoinMode` enforced from the
         * other side, and it replaces it: there is no mode left for `open-join` to disagree
         * with.
         */
        private fun checkRemovedWorkspaceKeys(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            if (snapshot.workspacesProvisioningMode != null) {
                violations +=
                    "datapipelines.workspaces.provisioning-mode is set but was REMOVED in RBAC round 1 " +
                    "(§3.17): workspaces are created by super admins, and the workspace that ships is " +
                    "'demo', which every user with no membership joins as a viewer on first login. " +
                    "Remove the key."
            }
            if (snapshot.workspacesOpenJoinSet) {
                violations +=
                    "datapipelines.workspaces.open-join is set but was REMOVED in RBAC round 1 (§3.17): " +
                    "there is no self-service join — a super admin adds members, with their roles. " +
                    "Remove the key."
            }
        }

        // §7 / §3.18 — the "an examples file nothing will read" check went with the
        // provisioning modes. `ExampleContentSeeder` now runs from `DemoWorkspaceSeeder` when
        // it CREATES `demo`, once in a deployment's life (D-R11), so there is no mode left for
        // the file to be unreachable under. What remains is `checkBootstrapActorConfigured`'s
        // rule that seeding needs an actor.

        /**
         * §7 / §3.18 — bootstrap datasource registration needs an actor.
         *
         * `datasources.created_by` is `NOT NULL REFERENCES users(id)` and registration runs
         * before anyone has logged in, so `datapipelines.bootstrap.datasources-file` without
         * `datapipelines.auth.bootstrap-admin-email` cannot work. Silence here would surface as
         * a foreign-key error mid-startup naming neither key; this names both.
         *
         * `examples-file` deliberately has NO such rule: seeding runs at first login, under the
         * identity of the user logging in, and needs no configured admin.
         */
        private fun checkBootstrapActorConfigured(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            if (snapshot.bootstrapDatasourcesFile.isNullOrBlank()) return
            if (snapshot.bootstrapAdminEmail.isNullOrBlank()) {
                violations +=
                    "datapipelines.bootstrap.datasources-file is set but " +
                    "datapipelines.auth.bootstrap-admin-email is not (§3.18): bootstrap-registered " +
                    "datasources are created_by that user, and the row is pre-provisioned from that " +
                    "address before any login. Set both keys, or neither."
            }
        }

        /**
         * §7 / auth.md §4.4 — an OIDC provider may not be named after a system placeholder.
         *
         * `OidcSuccessHandler` writes the provider's configured NAME (the Spring registration
         * id) verbatim into `users.provider`, and the system writes two placeholder values of
         * its own there: `bootstrap` for the pre-provisioned admin (§6.1), `local` for an
         * admin-created password account (§5A), `system` for the system service account
         * (§4.5, R7), and `key` for an API or server key's own identity (#215, auth.md §4.7) —
         * the last two's entire safety argument is that no external identity can link to
         * them. A provider named any one of them makes external
         * identities land on rows the system labels system-created — the two become
         * indistinguishable in `users`, in the audit trail and in the `(provider,
         * provider_subject)` uniqueness the schema enforces. Nothing else reserves the names
         * (021/F8), so startup does, at the loudest point available.
         *
         * The reservation is on the NAME alone: an entry with a blank `client-id` is ignored
         * everywhere else, but it is one env var away from being the provider that writes those
         * rows, and renaming it costs nothing today. Matched case-insensitively and trimmed, so
         * a near-miss spelling cannot be argued into the same namespace.
         */
        private fun checkReservedProviderNames(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            snapshot.oidcProviders.forEach { provider ->
                val name = provider.name.trim().lowercase()
                if (name in RESERVED_PROVIDER_NAMES) {
                    violations +=
                        "OIDC provider '${provider.name}': the name '$name' is reserved for the identities the " +
                        "system creates itself (users.provider = '$name'); an external provider under that name " +
                        "would be indistinguishable from them. Rename the provider."
                }
            }
        }

        /**
         * §7 / §3.19 — the SENDER half of promotion: a target named without its key.
         *
         * `datapipelines.deployment.promotion.target.base-url` without
         * `…target.server-key` is a promotion that cannot authenticate: every push would be
         * refused by the receiver with `auth.promotion.key_invalid`, at the end of a UI action
         * a human took, with nothing in the sender's own configuration to point at. The pair
         * is meaningless apart, so startup names both keys.
         *
         * The reverse is NOT a violation: a `server-key` with no target is an ordinary
         * RECEIVER, which is the common case ([Versioning §10.6](versioning.md) — a deployment
         * may receive, send, both, or neither). The receiver-that-also-authors combination is
         * a WARN, and it belongs to `AuthoringStartupCheck`, which can read the repositories.
         *
         * Presence, never values: the key is a bearer secret and must not reach a violation
         * message (the §7 report is logged).
         */
        private fun checkPromotionTarget(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            if (snapshot.promotionTargetBaseUrl.isNullOrBlank()) return
            if (!snapshot.promotionTargetKeySet) {
                violations +=
                    "datapipelines.deployment.promotion.target.base-url is set but " +
                    "datapipelines.deployment.promotion.target.server-key is not (§3.19): the target's pre-shared " +
                    "key is what authenticates the push, so every promotion would be refused. Set both, or neither."
            }
        }

        /**
         * §7 / §3.19 — the RECEIVER half's deprecated pre-shared value (091, auth.md §7.7).
         *
         * `datapipelines.deployment.promotion.server-key` is superseded by a `server`-kind API
         * key: mintable by an admin on the API screen, expiring, revocable, rotatable without a
         * restart, and visible in the key list like every other credential. A configured value
         * still works for ONE release so an upgrade does not break an existing promotion pair —
         * and it WARNs here, because a credential that only a file knows about is exactly the
         * kind that outlives the person who set it.
         *
         * Presence, never the value: the key is a bearer secret and the §7 report is logged.
         */
        private fun checkPromotionServerKeyDeprecated(
            snapshot: ConfigSnapshot,
            warnings: MutableList<String>,
        ) {
            if (!snapshot.promotionServerKeySet) return
            warnings +=
                "datapipelines.deployment.promotion.server-key is DEPRECATED (§3.19, auth.md §7.7) and will be " +
                "removed in the next release. Mint a 'server'-kind API key on the API screen and give it to the " +
                "sending deployment as its datapipelines.deployment.promotion.target.server-key, then unset this " +
                "value. Both credentials are accepted until then."
        }

        /**
         * §3.3 (108 §C) — the staging budget is PER EXECUTION, so
         * `max-concurrent-executions-per-instance × staging.h2.max-memory-mb` is what the JVM can
         * actually be asked for, and the shipped defaults ask for 100 GB.
         *
         * A **warning, not a refusal**, and the distinction is the point. The number is a
         * CEILING each execution may reach, not one it will; a deployment that knows its
         * pipelines stage tens of megabytes is right to run 100 slots against a 1 GB budget, and
         * refusing that would break every default installation on the day this shipped. What an
         * operator cannot do is notice the arithmetic on their own — the two keys live in
         * different sections of configuration.md and neither mentions the other — so the fix is
         * to say it once, with all three numbers and the ratio, and let them decide.
         *
         * 0.8 × max heap: above that the sum of the budgets exceeds what the JVM could grant even
         * if it did nothing else, so the `max_memory_mb` guard is a promise the process cannot
         * keep. Below it there is at least a coherent reading.
         *
         * `Runtime.maxMemory()` is the container-aware figure under `UseContainerSupport` (on by
         * default since 10), so this reads the cgroup limit in production and the `-Xmx` on a
         * laptop, which are the two cases that exist.
         */
        private fun checkStagingBudgetPressure(
            snapshot: ConfigSnapshot,
            warnings: MutableList<String>,
        ) {
            val slots = snapshot.executorMaxConcurrentPerInstance?.trim()?.toIntOrNull() ?: DEFAULT_MAX_CONCURRENT_PER_INSTANCE
            val budgetMb = snapshot.stagingMaxMemoryMb?.trim()?.toLongOrNull() ?: DEFAULT_STAGING_MAX_MEMORY_MB
            if (slots <= 0 || budgetMb <= 0) return
            // The heap comes off the SNAPSHOT, not off `Runtime` — this class's KDoc promises the
            // checks are pure functions of a `ConfigSnapshot`, and reading the live JVM here broke
            // that: every existing test that asserts an exact warning count started seeing this
            // one, because a test JVM's heap is small and the shipped defaults (100 × 1024 MB)
            // exceed 0.8 × anything reasonable. A null heap means "not supplied" and skips the
            // check, which is what keeps a snapshot-driven test asserting only what it set up.
            val maxHeapMb = snapshot.maxHeapMb ?: return
            if (maxHeapMb <= 0) return
            val committedMb = slots.toLong() * budgetMb
            if (committedMb <= (maxHeapMb * STAGING_PRESSURE_RATIO).toLong()) return
            warnings +=
                "datapipelines.executor.max-concurrent-executions-per-instance=$slots × " +
                "datapipelines.staging.h2.max-memory-mb=$budgetMb = ${committedMb}MB of tempdb budget, " +
                "against a ${maxHeapMb}MB max heap (ratio ${"%.1f".format(committedMb.toDouble() / maxHeapMb)}×). " +
                "The staging budget is PER EXECUTION, so concurrent executions can be admitted that together " +
                "exceed the heap; the per-execution limit would then be enforced by an OOM rather than by " +
                "pipeline.staging.memory_limit_exceeded. Lower one of the two keys, or raise the heap, if this " +
                "deployment's pipelines actually stage near their budget (configuration.md §3.3)."
        }

        /**
         * §7 / §3.2 — the executor concurrency key rename's one-release alias (050/R2).
         *
         * `max-concurrent-executions-global` is deprecated in favour of
         * `max-concurrent-executions-per-instance` (the limit has always been per JVM; the old
         * name was false at N replicas). Three behaviors, one place:
         *
         *  - **Alias alone** → one WARN naming the new key; the alias's value is what runs
         *    (the bridge `ExecutorProperties.effectiveMaxConcurrentExecutionsPerInstance`).
         *  - **Both set and differing** → refuse: two keys claiming different limits is an
         *    operator error the API must not silently resolve.
         *  - **Both set and equal** → the WARN only — no ambiguity exists.
         *
         * Presence honesty (and its one documented corner): the NEW key always resolves to a
         * value because application.yml supplies its default, so "set" is detected as "differs
         * from the documented default (100)". The corner — alias set AND the new key explicitly
         * set to exactly the default — is indistinguishable from "alias alone"; the alias wins
         * there and the WARN states the value in effect. Anything off the default differs
         * detectably and is refused as specified.
         */

        private fun checkExecutorConcurrencyAlias(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
            warnings: MutableList<String>,
        ) {
            val aliasRaw = snapshot.executorMaxConcurrentGlobal?.trim() ?: return
            val alias = aliasRaw.toIntOrNull() ?: return // a non-integer fails binding loudly
            val canonicalRaw = snapshot.executorMaxConcurrentPerInstance?.trim()
            val canonical = canonicalRaw?.toIntOrNull()
            warnings +=
                "event=config.executor_concurrency_alias_used alias_value=$alias " +
                "message=\"datapipelines.executor.max-concurrent-executions-global is deprecated; " +
                "its value ($alias) is in effect. Rename the setting to " +
                "datapipelines.executor.max-concurrent-executions-per-instance (removed next release)\""
            if (canonical != null && canonical != DEFAULT_CONCURRENT_EXECUTIONS && canonical != alias) {
                violations +=
                    "datapipelines.executor.max-concurrent-executions-global ($alias) and " +
                    "datapipelines.executor.max-concurrent-executions-per-instance ($canonical) are both " +
                    "set and differ (§3.2); remove the deprecated alias or make the values agree."
            }
        }

        /**
         * §7 — passwordless Redis off loopback is a WARNING under `development`. Under
         * `hardened` the same state is [PostureRules.checkHardenedRedisPassword]'s REFUSAL
         * (#189), and this rule stays quiet there: one line per fact, and a refusal's line
         * is the one that matters.
         */
        private fun checkRedisAuthWarning(
            snapshot: ConfigSnapshot,
            warnings: MutableList<String>,
        ) {
            val env = DeploymentEnv.resolveEnv(snapshot.env, snapshot.deploymentName)
            if (DeploymentEnv.resolvePosture(snapshot.posture, env) == DeploymentEnv.HARDENED) return
            val redisHost = snapshot.redisHost?.trim()
            if (snapshot.redisPassword.isNullOrBlank() && redisHost != null && !isLoopback(redisHost)) {
                warnings +=
                    "event=config.redis_no_password redis_host=$redisHost " +
                    "message=\"datapipelines.redis.password is empty and the host is not loopback; " +
                    "production Redis holds materialized caller results (deployment.md §9)\""
            }
        }

        /** §3.38 (#1363) — one check per timer, so the refusal names each bad key. */
        private fun validateConfigurationTimers(
            snapshot: ConfigSnapshot,
            violations: MutableList<String>,
        ) {
            ConfigurationTimerRules.checkConfigurationReconcileSeconds(snapshot, violations)
            ConfigurationTimerRules.checkConfigurationExpirySeconds(snapshot, violations)
            ConfigurationTimerRules.checkConfigurationPollSeconds(snapshot, violations)
            ConfigurationTimerRules.checkConfigurationRetentionSeconds(snapshot, violations)
        }

        /**
         * Reads the snapshot out of the live [Environment] (relaxed binding, per module keys).
         *
         * A flat property-by-property mapping onto every §7-checked key, not complex logic — the
         * same shape `SecurityConfig.kt` and `PipelineExecutor.kt` already suppress `LongMethod` for.
         */
        @Suppress("LongMethod")
        internal fun snapshotFrom(
            environment: Environment,
            activityManaged: Boolean = false,
            containerMemoryLimit: ContainerMemoryLimitSource = CgroupMemoryLimitSource(),
        ): ConfigSnapshot = startupSnapshot(environment, activityManaged, containerMemoryLimit, PagesStartup(environment))

        @Suppress("LongMethod")
        private fun startupSnapshot(
            environment: Environment,
            activityManaged: Boolean,
            containerMemoryLimit: ContainerMemoryLimitSource,
            pagesStartup: PagesStartup,
        ): ConfigSnapshot =
            ConfigSnapshot(
                datasourceUrl = environment.getProperty("spring.datasource.url"),
                datasourceUsername = environment.getProperty("spring.datasource.username"),
                datasourcePassword = environment.getProperty("spring.datasource.password"),
                redisHost = environment.getProperty("datapipelines.redis.host"),
                redisPassword = environment.getProperty("datapipelines.redis.password"),
                redisCommandTimeout = environment.getProperty("datapipelines.redis.command-timeout"),
                redisConnectTimeout = environment.getProperty("datapipelines.redis.connect-timeout"),
                jwtSecret = environment.getProperty("datapipelines.jwt.secret"),
                dbEncryptionKey = environment.getProperty("datapipelines.db.encryption-key"),
                // §3.20 — the provider seam. The rotation keys are a MAP whose entries a property
                // lookup cannot enumerate, so they come through the same Binder the wiring uses
                // (DomainConfiguration.SpringKeyProviderConfig): two readers of one config key
                // that disagreed would be exactly the drift this validator exists to catch.
                dbKeyProvider = environment.getProperty("datapipelines.db.key-provider"),
                dbEncryptionKeys =
                    Binder
                        .get(environment)
                        .bind("datapipelines.db.encryption-keys", Bindable.mapOf(String::class.java, String::class.java))
                        .orElseGet { emptyMap() },
                dbEncryptionKeyCurrent = environment.getProperty("datapipelines.db.encryption-key-current"),
                uiTheme = environment.getProperty("datapipelines.ui.theme"),
                uiActivelyDevelopedDays =
                    if (activityManaged) null else environment.getProperty("datapipelines.ui.actively-developed-days"),
                configurationReconcileSeconds = environment.getProperty("datapipelines.configuration.reconcile-seconds"),
                configurationExpirySeconds = environment.getProperty("datapipelines.configuration.expiry-seconds"),
                configurationPollSeconds = environment.getProperty("datapipelines.configuration.poll-seconds"),
                configurationRetentionSeconds = environment.getProperty("datapipelines.configuration.retention-seconds"),
                oidcProviders = oidcProviders(environment),
                resultTtlMinSeconds = environment.getProperty("datapipelines.result.ttl-min-seconds", Long::class.java),
                resultTtlDefaultSeconds = environment.getProperty("datapipelines.result.ttl-default-seconds", Long::class.java),
                resultTtlMaxSeconds = environment.getProperty("datapipelines.result.ttl-max-seconds", Long::class.java),
                endpointsTimeoutMinSeconds = environment.getProperty("datapipelines.endpoints.timeout-min-seconds", Int::class.java),
                endpointsTimeoutDefaultSeconds =
                    environment.getProperty("datapipelines.endpoints.timeout-default-seconds", Int::class.java),
                endpointsTimeoutMaxSeconds = environment.getProperty("datapipelines.endpoints.timeout-max-seconds", Int::class.java),
                endpointsKeyRequestBudgetWindowSeconds =
                    environment.getProperty("datapipelines.endpoints.key-request-budget.window-seconds", Int::class.java),
                endpointsKeyRequestBudgetMaxRequests =
                    environment.getProperty("datapipelines.endpoints.key-request-budget.max-requests", Int::class.java),
                endpointsCaptureWindowSeconds = environment.getProperty("datapipelines.endpoints.capture-window-seconds"),
                endpointsCaptureDetailRetentionHours = environment.getProperty("datapipelines.endpoints.capture-detail-retention-hours"),
                workspacesProvisioningMode = environment.getProperty("datapipelines.workspaces.provisioning-mode"),
                // Whether the key is PRESENT, not what it says: a removed key is refused for
                // being set at all, and `open-join: false` is still a deployment that believes
                // in a knob that no longer exists.
                workspacesOpenJoinSet = environment.getProperty("datapipelines.workspaces.open-join") != null,
                // The rename's removed keys: any of the nine `datapipelines.transform.*` keys
                // set at all is refused by name (the property class now binds
                // `datapipelines.script.*`, so without this check a stale key would bind
                // nothing and the deployment would run on defaults silently).
                transformLegacyKeysSet =
                    ScriptRules.REMOVED_TRANSFORM_KEY_SUFFIXES.any { environment.getProperty("datapipelines.transform.$it") != null },
                bootstrapDatasourcesFile = environment.getProperty("datapipelines.bootstrap.datasources-file"),
                bootstrapExamplesFile = environment.getProperty("datapipelines.bootstrap.examples-file"),
                bootstrapDemoApiKey = environment.getProperty("datapipelines.bootstrap.demo-api-key"),
                bootstrapAdminEmail = environment.getProperty("datapipelines.auth.bootstrap-admin-email"),
                localEnabled = environment.getProperty("datapipelines.auth.local.enabled", Boolean::class.java) ?: false,
                // Presence flags ONLY — the seed values are credentials and must never
                // reach a validation message or the logged snapshot.
                localBootstrapPasswordSet =
                    !environment.getProperty("datapipelines.auth.local.bootstrap-password").isNullOrBlank(),
                localBootstrapPasswordHashSet =
                    !environment.getProperty("datapipelines.auth.local.bootstrap-password-hash").isNullOrBlank(),
                localLockoutMaxFailures = environment.getProperty("datapipelines.auth.local.lockout.max-failures"),
                localLockoutDurationMinutes = environment.getProperty("datapipelines.auth.local.lockout.duration-minutes"),
                authBaseUrl = environment.getProperty("datapipelines.auth.base-url"),
                oauthEnabled = environment.getProperty("datapipelines.auth.oauth.enabled", Boolean::class.java) ?: false,
                oauthMfaPerAccount = environment.getProperty("datapipelines.auth.oauth.mfa-per-account"),
                oauthProtocolBounds = AuthOAuthRules.readProtocolBounds(environment::getProperty),
                authMfaRequired = environment.getProperty(ManagementMfaDecision.KEY),
                providerReadTimeoutSeconds = environment.getProperty("datapipelines.auth.oidc.provider-read-timeout-seconds"),
                // 050/R2 §7 — the executor concurrency alias pair (raw values; presence is the signal).
                executorMaxConcurrentGlobal = environment.getProperty("datapipelines.executor.max-concurrent-executions-global"),
                executorMaxConcurrentPerInstance = environment.getProperty("datapipelines.executor.max-concurrent-executions-per-instance"),
                executorNodeQueryTimeoutMaxSeconds = environment.getProperty("datapipelines.executor.node-query-timeout-max-seconds"),
                executorLifecycleWriteTimeoutSeconds = environment.getProperty("datapipelines.executor.lifecycle-write-timeout-seconds"),
                datasourcesManagedRetireCeilingSeconds =
                    environment.getProperty("datapipelines.datasources.managed-retire-ceiling-seconds"),
                executorNodeQueryTimeoutSecondsByDialect = executorNodeQueryTimeoutSecondsByDialect(environment),
                stagingMaxMemoryMb = environment.getProperty("datapipelines.staging.h2.max-memory-mb"),
                maxHeapMb = Runtime.getRuntime().maxMemory() / BYTES_PER_MB,
                maxHeapBytes = Runtime.getRuntime().maxMemory(),
                containerMemoryLimit = containerMemoryLimit.read(),
                // §3.19 promotion (055). The base-url is an ordinary value; both keys are
                // bearer secrets and are carried as PRESENCE only — the §7 report is logged.
                promotionTargetBaseUrl = environment.getProperty("datapipelines.deployment.promotion.target.base-url"),
                promotionTargetKeySet = !environment.getProperty("datapipelines.deployment.promotion.target.server-key").isNullOrBlank(),
                promotionServerKeySet =
                    !environment.getProperty("datapipelines.deployment.promotion.server-key").isNullOrBlank(),
                // §3.19 (#523) — the three keys of one press, raw: a word is a NAMED violation.
                promotionMaxPlanVersions = environment.getProperty("datapipelines.deployment.promotion.max-plan-versions"),
                promotionPlanDeadlineSeconds = environment.getProperty("datapipelines.deployment.promotion.plan-deadline-seconds"),
                promotionRunBudgetSeconds = environment.getProperty("datapipelines.deployment.promotion.run-budget-seconds"),
                promotionMaxTargetResponseBytes =
                    environment.getProperty("datapipelines.deployment.promotion.max-target-response-bytes"),
                // §3.21 (calculators design §0.1) — org facts. Raw strings so a malformed value
                // becomes a NAMED violation here instead of a binder crash at bean creation.
                orgCurrencyName = environment.getProperty("datapipelines.org.currency.name"),
                orgCurrencySymbol = environment.getProperty("datapipelines.org.currency.symbol"),
                orgFiscalStartDate = environment.getProperty("datapipelines.org.fiscal-start-date"),
                orgWeekStart = environment.getProperty("datapipelines.org.week-start"),
                orgTimezone = environment.getProperty("datapipelines.org.timezone"),
                orgLocale = environment.getProperty("datapipelines.org.locale"),
                orgCurrencyCode = environment.getProperty("datapipelines.org.currency.code"),
                // §3.28 (7b, #7) — the script budgets.
                scriptEvaluateTimeoutSeconds =
                    environment.getProperty(
                        "datapipelines.script.evaluate-timeout-seconds",
                        Long::class.java,
                    ),
                scriptSuiteTimeoutSeconds =
                    environment.getProperty(
                        "datapipelines.script.suite-timeout-seconds",
                        Long::class.java,
                    ),
                scriptAbandonGraceSeconds =
                    environment.getProperty(
                        "datapipelines.script.abandon-grace-seconds",
                        Long::class.java,
                    ),
                scriptPoolSize = environment.getProperty("datapipelines.script.pool-size", Long::class.java),
                scriptPoolQueue = environment.getProperty("datapipelines.script.pool-queue", Long::class.java),
                scriptMaxInputRows = environment.getProperty("datapipelines.script.max-input-rows", Long::class.java),
                scriptMaxValueBytes = environment.getProperty("datapipelines.script.max-value-bytes", Long::class.java),
                scriptMaxStringBytes =
                    environment.getProperty(
                        "datapipelines.script.max-string-bytes",
                        Long::class.java,
                    ),
                scriptMaxDepth = environment.getProperty("datapipelines.script.max-depth", Long::class.java),
                scriptJs =
                    mapOf(
                        "datapipelines.script.js.isolate-dir" to environment.getProperty("datapipelines.script.js.isolate-dir"),
                        "datapipelines.script.js.max-heap-mb" to environment.getProperty("datapipelines.script.js.max-heap-mb"),
                        "datapipelines.script.js.isolate-memory-mb" to environment.getProperty("datapipelines.script.js.isolate-memory-mb"),
                        "datapipelines.script.js.max-statements" to environment.getProperty("datapipelines.script.js.max-statements"),
                        "datapipelines.script.js.max-ast-depth" to environment.getProperty("datapipelines.script.js.max-ast-depth"),
                        "datapipelines.script.js.max-stack-frames" to environment.getProperty("datapipelines.script.js.max-stack-frames"),
                        "datapipelines.script.js.max-output-bytes" to environment.getProperty("datapipelines.script.js.max-output-bytes"),
                        "datapipelines.script.js.max-result-mb" to environment.getProperty("datapipelines.script.js.max-result-mb"),
                        "datapipelines.script.js.max-input-mb" to environment.getProperty("datapipelines.script.js.max-input-mb"),
                    ),
                scriptJsLoaderPath = ScriptRules.effectiveLoaderPath(),
                // §3.30 (#194) — the parameter engine's limits, raw strings (a malformed value is a named violation).
                parameters = ParametersRules.KEYS.associateWith { environment.getProperty(it) },
                // §3.33 (#10) — the dashboard documents' bounds, raw strings (a malformed value is a named violation).
                visualization = VisualizationRules.KEYS.associateWith { environment.getProperty(it) },
                // §3.34 (#10 L2) — the dashboard runtime's numbers, raw strings likewise.
                dashboards = DashboardRuntimeRules.KEYS.associateWith { environment.getProperty(it) },
                // §3.36 (#785) — raw strings, but the four S3 credentials as PRESENCE only (LakeRules.carried).
                lake = LakeRules.KEYS.associateWith { LakeRules.carried(it, environment.getProperty(it)) },
                // §3.29 / §7 (#957) — the scheduler's switch and thread count, raw, for the maintenance-threads rule.
                scheduler = SchedulerThreadsRules.KEYS.associateWith { environment.getProperty(it) },
                // §3.31 (#279) — the request-body cap, raw (a malformed value is a named violation).
                webMaxRequestBytes = environment.getProperty("datapipelines.web.max-request-bytes"),
                activeProfiles = environment.activeProfiles.toSet(),
                vendoredThemes = vendoredThemes(),
                // §3.23 (075) — the org's label, the product's posture, the demo flag, and the
                // one deprecated alias. Read through DeploymentEnv's constants so `app` and
                // `web` cannot drift about which key is which.
                env = environment.getProperty(DeploymentEnv.ENV_KEY),
                posture = environment.getProperty(DeploymentEnv.POSTURE_KEY),
                demo = environment.getProperty(DeploymentEnv.DEMO_KEY),
                deploymentName = environment.getProperty(DeploymentEnv.LEGACY_ENV_KEY),
                authAllowLocalOnly =
                    environment.getProperty("datapipelines.auth.allow-local-only", Boolean::class.java) ?: false,
                authoringEnabled = PostureRules.authoringEnabledOf(environment), // §3.19 (#786 §E.4)
                mail = MailRules.snapshot(environment),
                resultRetention = ResultRetentionRules.snapshot(environment),
                pagesAdmission = PagesAdmissionRules.read(environment),
                pagesCapabilitiesViolation = pagesStartup.violation(),
                pagesLimitViolations = PagesProperties.violations(environment),
                businessEnabledRaw = environment.getProperty(BusinessRules.ENABLED_KEY),
                businessTrustedOrigins = businessTrustedOriginsOf(environment),
            ).withMetadataDatabase(environment)

        /** §3.37 (#1293 round 5) — the two origin lists, bound as the wiring binds them (comma lists and indexed keys). */
        private fun businessTrustedOriginsOf(environment: Environment): Map<String, List<String>> =
            listOf(BusinessRules.MANAGED_JWKS_ORIGINS_KEY, BusinessRules.NATIVE_REDIRECT_ORIGINS_KEY).associateWith { key ->
                Binder.get(environment).bind(key, Bindable.listOf(String::class.java)).orElseGet { emptyList() }
            }

        /**
         * §3.2 (156, #2) — the per-dialect map, read through the same Binder the map-typed
         * rotation keys above use: a property lookup cannot enumerate a map's entries.
         */
        private fun executorNodeQueryTimeoutSecondsByDialect(environment: Environment): Map<String, String> =
            Binder
                .get(environment)
                .bind(
                    "datapipelines.executor.node-query-timeout-seconds-by-dialect",
                    Bindable.mapOf(String::class.java, String::class.java),
                ).orElseGet { emptyMap() }

        /**
         * The configured providers, through the SAME Binder `AuthProperties` is bound with (#655).
         * The list is taken whole from the highest-precedence source that names any element of
         * it — so an index-by-index Environment lookup, which this was until #655, could read an
         * entry the application never binds: a test that re-declares `providers[1]` as an OIDC
         * entry would have inherited the shipped `github` entry's `protocol: oauth2` and endpoints
         * from application.yml. A missing `name` still binds as empty and is reported, never skipped.
         */
        private fun oidcProviders(environment: Environment): List<OidcProviderSnapshot> =
            Binder
                .get(environment)
                .bind("datapipelines.auth.oidc.providers", Bindable.listOf(OidcProviderSnapshot::class.java))
                .orElseGet { emptyList() }

        /**
         * The vendored theme names, or **null** when the design-system assets are not on the
         * classpath at all (pre-P8) — the difference between "validate" and "nothing to validate
         * against". Enumerated jar-safe through [VendoredThemes.names] (025 B1, the T21 class):
         * this used to resolve the directory through `ClassPathResource.file`, which returns
         * null inside every packaged deployment — the §7 theme startup check was silently
         * deferred in exactly the deployments that matter, the jars.
         */
        private fun vendoredThemes(): Set<String>? =
            co.datapipelines.web.ui.VendoredThemes
                .names()
                ?.toSet()

        private fun requirePresent(
            value: String?,
            key: String,
            envVar: String,
            violations: MutableList<String>,
        ) {
            if (value.isNullOrBlank()) violations += "$key is missing (set $envVar) — required by configuration.md §2."
        }

        /** Base64-decodes [value]; a malformed value is itself a violation (and yields null). */
        private fun decodedBytes(
            value: String?,
            key: String,
            violations: MutableList<String>,
        ): ByteArray? {
            if (value.isNullOrBlank()) return null // already reported by requirePresent
            return runCatching { Base64.getDecoder().decode(value.trim()) }
                .getOrElse {
                    violations += "$key is not valid base64; §7 measures its strength on the decoded bytes."
                    null
                }
        }

        /** The host of a `jdbc:postgresql://host[:port]/db` URL (first of a comma list). */
        internal fun jdbcHost(url: String?): String? {
            val afterScheme = url?.substringAfter("://", "")?.takeIf { it.isNotEmpty() } ?: return null
            val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore(',')
            val bracketed = authority.substringAfter('[', "").substringBefore(']', "")
            if (bracketed.isNotEmpty()) return bracketed // IPv6 literal
            return authority.substringBefore(':').ifEmpty { null }
        }

        internal fun isLoopback(host: String?): Boolean = host == null || host in LOOPBACK_HOSTS || host.startsWith("127.")

        private const val JWT_SECRET_MIN_BYTES = 32
        private const val AES_KEY_BYTES = 32

        /**
         * The `datapipelines.db.key-provider` values this build ships, and its default.
         *
         * Literals, not imports — `datasources` is not on this module's compile classpath, and
         * a validator rule reads better as the string an operator types (the precedent
         * [RESERVED_PROVIDER_NAMES] set). `KeyProviders.known()` is the code-side authority;
         * `ConfigValidatorTest` asserts this set refuses an unknown name and accepts `env`.
         */
        private const val ENV_KEY_PROVIDER = "env"
        private const val DEFAULT_KEY_PROVIDER = ENV_KEY_PROVIDER
        private val KNOWN_KEY_PROVIDERS = setOf(ENV_KEY_PROVIDER)

        /** `datapipelines.db.encryption-key` is version 1, forever (datasources.md §7.2). */
        private const val ENV_PRIMARY_KEY_VERSION = 1

        /** The version is the credential blob's first byte, so it is one unsigned byte. */
        private const val KEY_VERSION_MIN = 1
        private const val KEY_VERSION_MAX = 255

        /**
         * §3.2 — the documented default of `max-concurrent-executions-per-instance`. The
         * presence heuristic in [checkExecutorConcurrencyAlias] treats a resolved canonical
         * value equal to this as "operator did not set it" (the yml default masks true
         * presence); the corner is documented on that check.
         */
        private const val DEFAULT_CONCURRENT_EXECUTIONS = 100
    }
}

/** Everything §7 checks, lifted out of the `Environment` so the rules are testable as data. */
internal data class ConfigSnapshot(
    val pagesAdmission: PagesAdmissionRules = PagesAdmissionRules(),
    val pagesCapabilitiesViolation: String? = null,
    val pagesLimitViolations: List<String> = emptyList(),
    val datasourceUrl: String?,
    val datasourceUsername: String?,
    val datasourcePassword: String?,
    /** §2 (#1236) — the migration login; null = key absent, and refused. The URL is null unless an operator set it. */
    val flywayUser: String? = null,
    val flywayPassword: String? = null,
    val flywayUrl: String? = null,
    /** §7 (#1236) — every Flyway placeholder as configured, so an override of the runtime login is a NAMED violation. */
    val flywayPlaceholders: Map<String, String> = emptyMap(),
    /** §3.26 (#1236) — the raw alias list, so a malformed entry is a NAMED violation; null = key absent. */
    val metadataHostAliases: String? = null,
    val redisHost: String?,
    val redisPassword: String?,
    /** §3.1 (#488) — the two client bounds as raw text, so a bad value is a NAMED violation; null = unset. */
    val redisCommandTimeout: String? = null,
    val redisConnectTimeout: String? = null,
    val jwtSecret: String?,
    val dbEncryptionKey: String?,
    /** §3.20 — which [co.datapipelines.datasources.crypto.KeyProvider] supplies data keys; unset = `env`. */
    val dbKeyProvider: String? = null,
    /** §3.20 — the optional rotation keys, `version -> base64`, raw so a bad version is a NAMED violation. */
    val dbEncryptionKeys: Map<String, String> = emptyMap(),
    /** §3.20 — which configured version new encryptions use; unset = the highest configured. */
    val dbEncryptionKeyCurrent: String? = null,
    val uiTheme: String?,
    /** §3.10 (#598b) — the actively developed window in days, raw so a bad value is a NAMED violation; null = key absent. */
    val uiActivelyDevelopedDays: String? = null,
    /** §3.38 (#1363) — the configuration refresh timers, raw so a bad value is a NAMED violation; null = key absent. */
    val configurationReconcileSeconds: String? = null,
    val configurationExpirySeconds: String? = null,
    val configurationPollSeconds: String? = null,
    val configurationRetentionSeconds: String? = null,
    val oidcProviders: List<OidcProviderSnapshot>,
    val resultTtlMinSeconds: Long?,
    val resultTtlDefaultSeconds: Long?,
    val resultTtlMaxSeconds: Long?,
    /** §3.22 (074) — the published-endpoint timeout bounds; null = key absent, the binder default applies. */
    val endpointsTimeoutMinSeconds: Int? = null,
    val endpointsTimeoutDefaultSeconds: Int? = null,
    val endpointsTimeoutMaxSeconds: Int? = null,
    /** §3.22 (#224) — the serve path's per-key request budget; null = key absent, the binder default applies. */
    val endpointsKeyRequestBudgetWindowSeconds: Int? = null,
    val endpointsKeyRequestBudgetMaxRequests: Int? = null,
    /** §3.22 (#1043) — the capture window and detail retention, raw so a bad value is a NAMED violation; null = key absent. */
    val endpointsCaptureWindowSeconds: String? = null,
    val endpointsCaptureDetailRetentionHours: String? = null,
    val workspacesProvisioningMode: String?,
    /** §3.17 — read here only for the open-join/closed cross-key rule; auth owns its semantics. */
    val workspacesOpenJoinSet: Boolean = false,
    /**
     * The TRANSFORM→SCRIPT node-type rename (script-node-rename lane, owner ruling
     * 2026-10-20): whether any removed `datapipelines.transform.*` key is set at all.
     * Presence, not value — like `workspacesOpenJoinSet`, a deployment that believes in a
     * knob that no longer exists is refused even when the value would have been harmless.
     */
    val transformLegacyKeysSet: Boolean = false,
    /** §3.18 — unset (or blank) = bootstrap datasource registration is off. */
    val bootstrapDatasourcesFile: String?,
    /** §3.18 — unset (or blank) = example seeding is off. Carried so the §7 log reports it. */
    val bootstrapExamplesFile: String?,
    /** §3.18 (#224) — the demo workspace's public api_caller key; blank = the demo API is off. */
    val bootstrapDemoApiKey: String? = null,
    /** §3.4 — read here only for the §3.18 cross-key rule; auth owns its semantics. */
    val bootstrapAdminEmail: String?,
    /** §3.4 — local password accounts enabled (auth.md §5A). */
    val localEnabled: Boolean = false,
    /** Presence ONLY (§7 checkLocalAuth) — the seed values are credentials, never carried. */
    val localBootstrapPasswordSet: Boolean = false,
    val localBootstrapPasswordHashSet: Boolean = false,
    /** Raw strings so a non-numeric value becomes a NAMED violation instead of a binder crash. */
    val localLockoutMaxFailures: String? = null,
    val localLockoutDurationMinutes: String? = null,
    /** §3.4 (#1237) — deployment origin for OAuth enabled HTTPS validation. */
    val authBaseUrl: String? = null,
    /** §3.4 (#1237) — OAuth toggle (management MFA enforces independently). */
    val oauthEnabled: Boolean = false,
    /** §3.4 (#1237) — raw so malformed MFA per-account budgets produce a named startup violation. */
    val oauthMfaPerAccount: String? = null,
    /** §3.4 (#1239) — the raw protocol lifetimes and budgets by key suffix, so a malformed one is a named violation. */
    val oauthProtocolBounds: Map<String, String> = emptyMap(),
    /** §3.4 (#1417) — raw `datapipelines.auth.mfa.required`; empty = derived, anything but `true`/`false` is a violation. */
    val authMfaRequired: String? = null,
    /** §3.4 — raw so malformed provider timeouts produce a named startup violation. */
    val providerReadTimeoutSeconds: String? = null,
    /** §3.2/§7 — raw values; ALIAS presence is the deprecation signal (050/R2). */
    val executorMaxConcurrentGlobal: String? = null,
    val executorMaxConcurrentPerInstance: String? = null,
    /** §3.2 (156, #2) — raw string so a non-numeric value is a NAMED violation, not a binder crash. */
    val executorNodeQueryTimeoutMaxSeconds: String? = null,
    /** §3.2 (#325) — raw, so a value past the start-wait ceiling or not a number is a NAMED violation. */
    val executorLifecycleWriteTimeoutSeconds: String? = null,
    /**
     * §3.36 (#824) — `datapipelines.datasources.managed-retire-ceiling-seconds`, raw; empty = derived from
     * [executorNodeQueryTimeoutMaxSeconds] (datasources.md §5.2). The reads rule's ceiling term.
     */
    val datasourcesManagedRetireCeilingSeconds: String? = null,
    /** §3.2 (156, #2) — the per-dialect map, raw values (`dialect wire -> seconds string`). */
    val executorNodeQueryTimeoutSecondsByDialect: Map<String, String> = emptyMap(),
    /** §3.3 — the PER-EXECUTION tempdb budget, read here only for the §C pressure warning. */
    val stagingMaxMemoryMb: String? = null,
    /**
     * The JVM's max heap in MB, or null when the caller did not supply one (every unit test that
     * is not about §C). `snapshotFrom` reads `Runtime.maxMemory()`, which is the container-aware
     * figure under `UseContainerSupport` — the cgroup limit in production, the `-Xmx` on a laptop.
     */
    val maxHeapMb: Long? = null,
    /**
     * #819 — the same `Runtime.maxMemory()` in bytes, the process memory admission's heap term (exact: no MB
     * truncation). Null = not supplied, which skips the sum.
     */
    val maxHeapBytes: Long? = null,
    /** #819 — the container's memory limit from its own source, never from the heap. Null = not supplied. */
    val containerMemoryLimit: ContainerMemoryLimit? = null,
    /** §3.19 (055) — the promotion SENDER's target, if any. */
    val promotionTargetBaseUrl: String? = null,
    /** §3.19 (055) — presence ONLY: the target's pre-shared key is a bearer secret. */
    val promotionTargetKeySet: Boolean = false,
    /** §3.19 (091) — the RECEIVER's deprecated pre-shared value; presence only, never the value. */
    val promotionServerKeySet: Boolean = false,
    /** §3.19 (#523) — `max-plan-versions`, raw. */
    val promotionMaxPlanVersions: String? = null,
    /** §3.19 (#523) — `plan-deadline-seconds`, raw. */
    val promotionPlanDeadlineSeconds: String? = null,
    /** §3.19 (#523) — `run-budget-seconds`, raw. */
    val promotionRunBudgetSeconds: String? = null,
    /** §3.19 (#1168) — `max-target-response-bytes`, raw. */
    val promotionMaxTargetResponseBytes: String? = null,
    /** §3.21 — raw organization settings for validation before projection. */
    val orgCurrencyName: String? = null,
    val orgCurrencySymbol: String? = null,
    val orgFiscalStartDate: String? = null,
    val orgWeekStart: String? = null,
    val orgTimezone: String? = null,
    val orgLocale: String? = null,
    val orgCurrencyCode: String? = null,
    // §3.28 (7b, #7) — the script budgets the bounds check reads.
    val scriptEvaluateTimeoutSeconds: Long? = null,
    val scriptSuiteTimeoutSeconds: Long? = null,
    val scriptAbandonGraceSeconds: Long? = null,
    val scriptPoolSize: Long? = null,
    val scriptPoolQueue: Long? = null,
    val scriptMaxInputRows: Long? = null,
    val scriptMaxValueBytes: Long? = null,
    val scriptMaxStringBytes: Long? = null,
    val scriptMaxDepth: Long? = null,
    /** §3.28 JavaScript bounds, raw so malformed values produce named startup violations. */
    val scriptJs: Map<String, String?> = emptyMap(),
    /** Launcher's path: system property first, then environment, never Spring application properties. */
    val scriptJsLoaderPath: String? = null,
    /** §3.30 (#194) — every `datapipelines.parameters.*` key as its raw string (`ParametersRules.KEYS`). */
    val parameters: Map<String, String?> = emptyMap(),
    /** §3.33 (#10) — every `datapipelines.visualization.*` key as its raw string (`VisualizationRules.KEYS`). */
    val visualization: Map<String, String?> = emptyMap(),
    /** §3.34 (#10 L2) — every `datapipelines.dashboards.*` key as its raw string (`DashboardRuntimeRules.KEYS`). */
    val dashboards: Map<String, String?> = emptyMap(),
    /** §3.36 (#785) — every `datapipelines.lake.*` key as its raw string (`LakeRules.KEYS`); the S3 credentials as presence only. */
    val lake: Map<String, String?> = emptyMap(),
    /** §3.29 (#957) — `datapipelines.scheduler.enabled` and `.threads` as raw strings (`SchedulerThreadsRules.KEYS`). */
    val scheduler: Map<String, String?> = emptyMap(),
    /** §3.31 (#279) — `datapipelines.web.max-request-bytes`, raw so a bad value is a NAMED violation. */
    val webMaxRequestBytes: String? = null,
    val activeProfiles: Set<String>,
    /** Null = no vendored theme assets on the classpath yet (pre-P8) — the §7 theme check defers. */
    val vendoredThemes: Set<String>?,
    /** §3.23 (075) — the ORG's label for this deployment; nothing branches on it. */
    val env: String? = null,
    /** §3.23 (075) — the PRODUCT's stance: `development` | `hardened`. Blank = undeclared. */
    val posture: String? = null,
    /** §3.23 (075) — the sample-data families to load; blank = off. Refused under `hardened`. */
    val demo: String? = null,
    /** §3.19 → §3.23 — 039's deployment-name key ([DeploymentEnv.LEGACY_ENV_KEY]), deprecated by 075. */
    val deploymentName: String? = null,
    /** §3.4 (075) — the explicit acknowledgement that a hardened deployment has no OIDC. */
    val authAllowLocalOnly: Boolean = false,
    /** §3.19 (#786 §E.4) — `datapipelines.deployment.authoring-enabled` as resolved; null = unset or unreadable. */
    val authoringEnabled: Boolean? = null,
    /** §3.27 (137) — the mail block, its own value so the snapshot builder stays readable. */
    val mail: MailSnapshot = MailSnapshot(),
    /** §3.5 (#1287) — retention durations, extended opt-in, workspace budgets, and retention bindings. */
    val resultRetention: ResultRetentionSnapshot = ResultRetentionSnapshot(),
    /** §3.37 (#1292) — raw `datapipelines.business.enabled` switch; unset = false. */
    val businessEnabledRaw: String? = null,
    /** §3.37 (#1293 round 5) — the Business trusted-origin lists by key; entries as configured. */
    val businessTrustedOrigins: Map<String, List<String>> = emptyMap(),
) {
    // Render diagnostic fields while keeping credentials and raw locale and currency input out of the log.
    @Suppress("LongMethod")
    override fun toString() =
        "ConfigSnapshot(" +
            "datasourceUrl=$datasourceUrl, " +
            "datasourceUsername=$datasourceUsername, " +
            "datasourcePassword=<redacted>, " +
            "flywayUser=$flywayUser, " +
            "flywayPassword=<redacted>, " +
            "flywayUrl=$flywayUrl, " +
            "flywayPlaceholders=${flywayPlaceholders.keys.sorted()}, " +
            "metadataHostAliases=$metadataHostAliases, " +
            "redisHost=$redisHost, " +
            "redisPassword=<redacted>, " +
            "redisCommandTimeout=$redisCommandTimeout, " +
            "redisConnectTimeout=$redisConnectTimeout, " +
            "jwtSecret=<redacted>, " +
            "dbEncryptionKey=<redacted>, " +
            "dbKeyProvider=$dbKeyProvider, " +
            "dbEncryptionKeys=<redacted, versions=${dbEncryptionKeys.keys.sorted()}>, " +
            "dbEncryptionKeyCurrent=$dbEncryptionKeyCurrent, " +
            "uiTheme=$uiTheme, " +
            "uiActivelyDevelopedDays=$uiActivelyDevelopedDays, " +
            "configurationReconcileSeconds=$configurationReconcileSeconds, " +
            "configurationExpirySeconds=$configurationExpirySeconds, " +
            "configurationPollSeconds=$configurationPollSeconds, " +
            "configurationRetentionSeconds=$configurationRetentionSeconds, " +
            "oidcProviders=$oidcProviders, " +
            "resultTtlMinSeconds=$resultTtlMinSeconds, " +
            "resultTtlDefaultSeconds=$resultTtlDefaultSeconds, " +
            "resultTtlMaxSeconds=$resultTtlMaxSeconds, " +
            "workspacesProvisioningMode=$workspacesProvisioningMode, " +
            "workspacesOpenJoinSet=$workspacesOpenJoinSet, " +
            "transformLegacyKeysSet=$transformLegacyKeysSet, " +
            "bootstrapDatasourcesFile=$bootstrapDatasourcesFile, " +
            "bootstrapExamplesFile=$bootstrapExamplesFile, " +
            "bootstrapAdminEmail=$bootstrapAdminEmail, " +
            "localEnabled=$localEnabled, " +
            "localBootstrapPasswordSet=$localBootstrapPasswordSet, " +
            "localBootstrapPasswordHashSet=$localBootstrapPasswordHashSet, " +
            "localLockoutMaxFailures=$localLockoutMaxFailures, " +
            "localLockoutDurationMinutes=$localLockoutDurationMinutes, " +
            "authBaseUrl=$authBaseUrl, " +
            "oauthEnabled=$oauthEnabled, " +
            "oauthMfaPerAccount=$oauthMfaPerAccount, " +
            "oauthProtocolBounds=$oauthProtocolBounds, " +
            "authMfaRequired=$authMfaRequired, " +
            "executorMaxConcurrentGlobal=$executorMaxConcurrentGlobal, " +
            "executorMaxConcurrentPerInstance=$executorMaxConcurrentPerInstance, " +
            "executorNodeQueryTimeoutMaxSeconds=$executorNodeQueryTimeoutMaxSeconds, " +
            "executorLifecycleWriteTimeoutSeconds=$executorLifecycleWriteTimeoutSeconds, " +
            "datasourcesManagedRetireCeilingSeconds=$datasourcesManagedRetireCeilingSeconds, " +
            "executorNodeQueryTimeoutSecondsByDialect=$executorNodeQueryTimeoutSecondsByDialect, " +
            "stagingMaxMemoryMb=$stagingMaxMemoryMb, " +
            "maxHeapMb=$maxHeapMb, " +
            "maxHeapBytes=$maxHeapBytes, " +
            "containerMemoryLimit=$containerMemoryLimit, " +
            "orgCurrencyName=$orgCurrencyName, " +
            "orgCurrencySymbol=$orgCurrencySymbol, " +
            "orgFiscalStartDate=$orgFiscalStartDate, " +
            "orgWeekStart=$orgWeekStart, " +
            "scriptEvaluateTimeoutSeconds=$scriptEvaluateTimeoutSeconds, " +
            "scriptSuiteTimeoutSeconds=$scriptSuiteTimeoutSeconds, " +
            "scriptAbandonGraceSeconds=$scriptAbandonGraceSeconds, " +
            "scriptPoolSize=$scriptPoolSize, " +
            "scriptPoolQueue=$scriptPoolQueue, " +
            "scriptMaxInputRows=$scriptMaxInputRows, " +
            "scriptMaxValueBytes=$scriptMaxValueBytes, " +
            "scriptMaxStringBytes=$scriptMaxStringBytes, " +
            "scriptMaxDepth=$scriptMaxDepth, " +
            "scriptJs=$scriptJs, scriptJsLoaderPath=$scriptJsLoaderPath, " +
            "parameters=$parameters, " +
            "lake=$lake, " +
            "scheduler=$scheduler, " +
            "webMaxRequestBytes=$webMaxRequestBytes, " +
            "orgTimezone=$orgTimezone, " +
            "activeProfiles=$activeProfiles, " +
            "vendoredThemes=$vendoredThemes, " +
            "env=$env, " +
            "posture=$posture, " +
            "demo=$demo, " +
            "deploymentName=$deploymentName, " +
            "authAllowLocalOnly=$authAllowLocalOnly, " +
            "authoringEnabled=$authoringEnabled, " +
            "mail=$mail, " +
            "businessEnabledRaw=$businessEnabledRaw, " +
            "businessTrustedOrigins=$businessTrustedOrigins)"
}

/**
 * §3.27 (137) — `datapipelines.mail.*` as the validator sees it. Raw strings, so a bad value is
 * a NAMED violation rather than a binder crash; `enabled` is DERIVED (host and from both set),
 * never a flag. The password is PRESENCE only — a §7 violation is a logged line — and the
 * derived `toString` therefore never carries it.
 */
internal data class MailSnapshot(
    /** §3.4 — read here only for the cross-key rule (the welcome mail's login URL); auth owns it. */
    val authBaseUrl: String? = null,
    val host: String? = null,
    val port: String? = null,
    val username: String? = null,
    val passwordSet: Boolean = false,
    val starttls: String? = null,
    val from: String? = null,
    val opsTo: String? = null,
    /** §3.29 (#442b) — the scheduler's notification flag, raw; read only for its cross-key rule. */
    val schedulerNotificationsEnabled: String? = null,
) {
    /** Mail is on exactly when [host] and [from] are set — the §3.27 derivation, spelled once here. */
    val enabled: Boolean get() = !host.isNullOrBlank() && !from.isNullOrBlank()
}

/**
 * One `datapipelines.auth.oidc.providers[]` entry (auth.md §11.1), bound by relaxed binding —
 * the §7-checked keys only; `AuthProperties.Provider` is the full binding.
 */
internal data class OidcProviderSnapshot(
    val approvedOrigins: List<String> = emptyList(),
    val name: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    val protocol: String = AuthProviderRules.PROTOCOL_OIDC,
    val issuerUri: String = "",
    val authorizationUri: String = "",
    val tokenUri: String = "",
    val userInfoUri: String = "",
    val userNameAttribute: String = "",
    val scopes: List<String> = emptyList(),
    val emailsUri: String? = null,
) {
    /**
     * Credentials present and the protocol's own keys present — what the hardened posture's
     * "an external provider is configured" means (§3.23). Shape errors are
     * [AuthProviderRules]' to name; this only answers whether the entry is complete.
     */
    val isFullyConfigured: Boolean
        get() =
            clientId.isNotBlank() &&
                clientSecret.isNotBlank() &&
                when (protocol) {
                    AuthProviderRules.PROTOCOL_OIDC -> {
                        issuerUri.isNotBlank()
                    }

                    AuthProviderRules.PROTOCOL_OAUTH2 -> {
                        listOf(authorizationUri, tokenUri, userInfoUri, userNameAttribute).all { it.isNotBlank() } &&
                            scopes.isNotEmpty()
                    }

                    else -> {
                        false
                    }
                }

    /** The `oauth2`-only keys this entry sets — an `oidc` entry must set none ([AuthProviderRules]). */
    fun oauth2OnlyKeysSet(): List<String> =
        listOfNotNull(
            "authorization-uri".takeIf { authorizationUri.isNotBlank() },
            "token-uri".takeIf { tokenUri.isNotBlank() },
            "user-info-uri".takeIf { userInfoUri.isNotBlank() },
            "user-name-attribute".takeIf { userNameAttribute.isNotBlank() },
            "scopes".takeIf { scopes.isNotEmpty() },
            "emails-uri".takeIf { !emailsUri.isNullOrBlank() },
        )

    override fun toString() =
        "OidcProviderSnapshot(" +
            "name=$name, " +
            "clientId=$clientId, " +
            "clientSecret=<redacted>, " +
            "protocol=$protocol, " +
            "issuerUri=$issuerUri, " +
            "authorizationUri=$authorizationUri, " +
            "tokenUri=$tokenUri, " +
            "userInfoUri=$userInfoUri, " +
            "userNameAttribute=$userNameAttribute, " +
            "scopes=$scopes, " +
            "emailsUri=$emailsUri)"
}

internal data class ValidationReport(
    val violations: List<String>,
    val warnings: List<String>,
    /** INFO lines of a passing boot (#819: the process memory admission's breakdown when admitted or not compared). */
    val notices: List<String> = emptyList(),
)
