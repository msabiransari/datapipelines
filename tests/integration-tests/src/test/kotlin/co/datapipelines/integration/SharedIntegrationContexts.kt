package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.util.AopTestUtils
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-worker-JVM shared application secrets and stateless OIDC discovery stub (#1259).
 *
 * Generated lazily via [SecureRandom] once per forked test JVM — never a literal in source or
 * logs. [jwtSecret] is 64 random bytes so both HS256 sessions (>= 32 bytes) and
 * `DashboardErrorReferenceE2eTest`'s HS512 pinned-algorithm refusal work on one shared secret;
 * [encryptionKey] is 32 random bytes (AES-256). [oidc] stays open for the lifetime of the worker
 * JVM and must never be closed by individual test classes.
 */
internal object SharedApp {
    private const val JWT_SECRET_BYTES = 64
    private const val ENCRYPTION_KEY_BYTES = 32
    private val random = SecureRandom()

    val jwtSecret: String by lazy { randomBase64(JWT_SECRET_BYTES) }
    val encryptionKey: String by lazy { randomBase64(ENCRYPTION_KEY_BYTES) }
    val oidc: OidcDiscoveryStub by lazy { OidcDiscoveryStub() }

    private fun randomBase64(bytes: Int): String = Base64.getEncoder().encodeToString(ByteArray(bytes).also { random.nextBytes(it) })
}

/**
 * Tier 1 — common root for every shareable `@SpringBootTest` integration suite (#1259).
 *
 * Carries only `@SpringBootTest(RANDOM_PORT)` and no `@DynamicPropertySource`,
 * `@TestPropertySource`, `@Import`, `@ActiveProfiles` or bean overrides.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
abstract class SharedIntegrationContextBase

/**
 * Tier 2 — canonical two-provider OIDC (`google` + `microsoft`) dynamic root (`G02_TwoOidc`).
 *
 * Declares the single `@DynamicPropertySource` for this auth family (containers, per-JVM secrets
 * and the complete indexed `datapipelines.auth.oidc.providers[...]` list). Scalar configuration
 * lives in `@TestPropertySource` so subclass variants can override individual scalars.
 */
@TestPropertySource(
    properties = [
        "management.server.port=0",
        "datapipelines.auth.base-url=http://localhost:8080",
    ],
)
@Suppress("UtilityClassWithPublicConstructor")
abstract class SharedTwoProviderOidcE2eBase : SharedIntegrationContextBase() {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun registerSharedProperties(registry: DynamicPropertyRegistry) {
            registerSharedInfrastructure(registry)
            registerOidcProviders(registry, listOf("google", "microsoft"))
        }
    }
}

/**
 * Tier 2 — canonical one-provider OIDC (`google`) dynamic root (`G03_OneOidc`).
 *
 * Declares the single `@DynamicPropertySource` for the single-provider OIDC family. The module
 * default (`config/application.properties`) keeps the scheduler in API mode without needing a
 * separate variant base.
 */
@TestPropertySource(
    properties = [
        "management.server.port=0",
        "datapipelines.auth.base-url=http://localhost:8080",
    ],
)
@Suppress("UtilityClassWithPublicConstructor")
abstract class SharedOneProviderOidcE2eBase : SharedIntegrationContextBase() {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun registerSharedProperties(registry: DynamicPropertyRegistry) {
            registerSharedInfrastructure(registry)
            registerOidcProviders(registry, listOf("google"))
        }
    }
}

/**
 * Tier 2 — canonical local-auth dynamic root (`G04_LocalAuth`), registering no OIDC provider list.
 */
@TestPropertySource(
    properties = [
        "management.server.port=0",
        "datapipelines.auth.local.enabled=true",
    ],
)
@Suppress("UtilityClassWithPublicConstructor")
abstract class SharedLocalAuthE2eBase : SharedIntegrationContextBase() {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun registerSharedProperties(registry: DynamicPropertyRegistry) {
            registerSharedInfrastructure(registry)
        }
    }
}

/**
 * Tier 3 — multi-class variant base (`G01_OneOidc`).
 *
 * The module default already puts every context in API mode (`config/application.properties:11`);
 * this base keeps the `false` its 23 classes declare and keys their own context, apart from the
 * 16 classes on the root.
 */
@TestPropertySource(
    properties = [
        "datapipelines.scheduler.enabled=false",
    ],
)
abstract class SharedOneProviderNoSchedulerE2eBase : SharedOneProviderOidcE2eBase()

/** Tier 3 — multi-class variant base (`G05_LocalAuth`: local auth + base-url + high rate limit). */
@TestPropertySource(
    properties = [
        "datapipelines.auth.base-url=http://localhost:8080",
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
    ],
)
abstract class SharedLocalAuthHighRateLimitE2eBase : SharedLocalAuthE2eBase()

/** Tier 3 — multi-class variant base (`G06_LocalAuth`: local auth + mutations + 100k key budget). */
@TestPropertySource(
    properties = [
        "datapipelines.endpoints.mutations-enabled=true",
        "datapipelines.endpoints.key-request-budget.max-requests=100000",
    ],
)
abstract class SharedLocalAuthMutationsKeyBudgetE2eBase : SharedLocalAuthE2eBase()

/** Tier 3 — multi-class variant base (`G07_LocalAuth`: local auth + mutations). */
@TestPropertySource(
    properties = [
        "datapipelines.endpoints.mutations-enabled=true",
    ],
)
abstract class SharedLocalAuthMutationsE2eBase : SharedLocalAuthE2eBase()

/** Tier 3 — multi-class variant base (`G08_TwoOidc`: two-provider OIDC + high rate limit). */
@TestPropertySource(
    properties = [
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
    ],
)
abstract class SharedTwoProviderHighRateLimitE2eBase : SharedTwoProviderOidcE2eBase()

/** Tier 3 — multi-class variant base (`G09_TwoOidc`: two-provider OIDC + member datasources enabled). */
@TestPropertySource(
    properties = [
        "datapipelines.workspaces.member-datasources-enabled=true",
    ],
)
abstract class SharedTwoProviderMemberDatasourcesE2eBase : SharedTwoProviderOidcE2eBase()

/** The 3 Tier-2 canonical roots declaring `@DynamicPropertySource` for shared contexts. */
internal val CANONICAL_SHARED_ROOTS: Set<Class<*>> =
    setOf(
        SharedTwoProviderOidcE2eBase::class.java,
        SharedOneProviderOidcE2eBase::class.java,
        SharedLocalAuthE2eBase::class.java,
    )

/** The 6 Tier-3 multi-class variant bases (subclasses must not declare `@TestPropertySource`). */
internal val MULTI_CLASS_VARIANT_BASES: Set<Class<*>> =
    setOf(
        SharedOneProviderNoSchedulerE2eBase::class.java,
        SharedLocalAuthHighRateLimitE2eBase::class.java,
        SharedLocalAuthMutationsKeyBudgetE2eBase::class.java,
        SharedLocalAuthMutationsE2eBase::class.java,
        SharedTwoProviderHighRateLimitE2eBase::class.java,
        SharedTwoProviderMemberDatasourcesE2eBase::class.java,
    )

/** All 9 multi-class shared bases (3 Tier-2 roots + 6 Tier-3 multi-class variant bases). */
internal val MULTI_CLASS_SHARED_BASES: Set<Class<*>> = CANONICAL_SHARED_ROOTS + MULTI_CLASS_VARIANT_BASES

private fun registerSharedInfrastructure(registry: DynamicPropertyRegistry) {
    registry.add("spring.datasource.url") { SharedE2e.postgres.jdbcUrl }
    registry.add("spring.datasource.username") { SharedE2e.postgres.username }
    registry.add("spring.datasource.password") { SharedE2e.postgres.password }
    registry.add("datapipelines.redis.password") { "" }
    registry.add("datapipelines.redis.host") { SharedE2e.redisHost }
    registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
    registry.add("datapipelines.jwt.secret") { SharedApp.jwtSecret }
    registry.add("datapipelines.db.encryption-key") { SharedApp.encryptionKey }
}

private fun registerOidcProviders(
    registry: DynamicPropertyRegistry,
    providers: List<String>,
) {
    providers.forEachIndexed { index, name ->
        registry.add("datapipelines.auth.oidc.providers[$index].name") { name }
        registry.add("datapipelines.auth.oidc.providers[$index].client-id") { "test-$name-client-id" }
        registry.add("datapipelines.auth.oidc.providers[$index].client-secret") { "test-$name-client-secret" }
        registry.add("datapipelines.auth.oidc.providers[$index].issuer-uri") { SharedApp.oidc.issuerFor(name) }
        registry.add("datapipelines.auth.oidc.providers[$index].display-name") { "Test $name" }
    }
}

private val CACHE_RESET_TARGETS: List<String> =
    listOf(
        "co.datapipelines.auth.AuthCache",
        "co.datapipelines.auth.LoginRateLimitFilter",
        "co.datapipelines.web.ratelimit.EndpointKeyBudgetFilter",
        "co.datapipelines.datasources.DatasourceMetadataCache",
        "co.datapipelines.datasources.LakeIntrospectionCache",
        "co.datapipelines.web.pipelines.PromotionTargetClient",
    )

private const val DATASOURCE_REGISTRY_CLASS = "co.datapipelines.datasources.DatasourceRegistry"
private const val AUTH_PROVIDER_IMPORTER_CLASS = "co.datapipelines.auth.AuthProviderConfigImporter"

/**
 * Synchronizes a live shared [ApplicationContext] with the current database state on class entry
 * and after every destructive [E2eClean] truncation:
 * 1. clears the in-memory `ConcurrentHashMap` caches/windows on the six stateful cache/filter beans;
 * 2. invokes `reconcilePools()` followed by `reapRetiredPools()` on `DatasourceRegistry` so deleted
 *    or replaced datasource rows are retired synchronously from live admission while drained pools
 *    hand off to `PoolCloser`;
 * 3. replaces the provider registry with the active context's own configured OIDC providers
 *    ([resyncAuthProviderRegistry], #1293).
 */
internal fun syncApplicationStateWithDatabase(appCtx: ApplicationContext) {
    if (appCtx is ConfigurableApplicationContext && !appCtx.isActive) return
    clearCrossClassCaches(appCtx)
    reconcileDatasourcePools(appCtx)
    resyncAuthProviderRegistry(appCtx)
}

private fun clearCrossClassCaches(appCtx: ApplicationContext) {
    for (className in CACHE_RESET_TARGETS) {
        val beanType = runCatching { Class.forName(className) }.getOrNull() ?: continue
        for (bean in appCtx.getBeansOfType(beanType).values) {
            clearConcurrentMaps(AopTestUtils.getTargetObject(bean), beanType)
        }
    }
}

private fun clearConcurrentMaps(
    target: Any,
    targetType: Class<*>,
) {
    var cls: Class<*>? = target.javaClass
    while (cls != null && cls != Any::class.java) {
        if (targetType.isAssignableFrom(cls)) {
            clearDeclaredConcurrentMaps(target, cls)
        }
        cls = cls.superclass
    }
}

private fun clearDeclaredConcurrentMaps(
    target: Any,
    cls: Class<*>,
) {
    for (field in cls.declaredFields) {
        if (ConcurrentHashMap::class.java.isAssignableFrom(field.type)) {
            field.isAccessible = true
            (field.get(target) as? MutableMap<*, *>)?.clear()
        }
    }
}

private fun reconcileDatasourcePools(appCtx: ApplicationContext) {
    val registryType = runCatching { Class.forName(DATASOURCE_REGISTRY_CLASS) }.getOrNull() ?: return
    val reconcile = registryType.getMethod("reconcilePools")
    val reap = registryType.getMethod("reapRetiredPools")
    for (registry in appCtx.getBeansOfType(registryType).values) {
        reconcile.invoke(registry)
        reap.invoke(registry)
    }
}

/**
 * Gives a context on the module's shared database its OWN identity providers (#1293). The application imports its
 * configured providers once per database and keeps what is stored after that, so on a database that another context
 * booted first this context would find that context's providers, sealed under that context's key. Empties the registry
 * and runs the context's own import. A context on a database of its own is left alone.
 */
internal fun resyncAuthProviderRegistry(appCtx: ApplicationContext) {
    if (!SharedE2e.isPostgresStarted) return
    val pg = SharedE2e.postgres
    if (appCtx.environment.getProperty("spring.datasource.url") != pg.jdbcUrl) return
    val importerType = runCatching { Class.forName(AUTH_PROVIDER_IMPORTER_CLASS) }.getOrNull() ?: return
    val importers = appCtx.getBeansOfType(importerType).values
    if (importers.isEmpty()) return
    DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { connection ->
        connection.createStatement().use { statement ->
            retryingDeadlockVictim { statement.execute("TRUNCATE public.auth_providers, public.auth_registry_state CASCADE") }
        }
    }
    val method = importerType.getMethod("importOnceOrCheckDrift")
    importers.forEach { method.invoke(it) }
}
