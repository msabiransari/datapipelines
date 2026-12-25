package co.datapipelines.integration

import org.junit.jupiter.api.ClassDescriptor
import org.junit.jupiter.api.ClassOrderer
import org.junit.jupiter.api.ClassOrdererContext
import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.Ordered
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.TestContext
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.support.AbstractTestExecutionListener
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Classification of a top-level test class for worker tracing, grouping and class ordering (#1259).
 */
internal data class SharedContextClassification(
    val kind: String,
    val group: String?,
    val dirty: String,
) {
    val isDirty: Boolean get() = dirty != DIRTY_NONE
    val groupOrDash: String get() = group ?: "-"

    companion object {
        const val KIND_SHARED = "SHARED"
        const val KIND_DEDICATED = "DEDICATED"
        const val KIND_NO_SBT = "NO_SBT"

        const val DIRTY_NONE = "NONE"
        const val DIRTY_AFTER_CLASS = "AFTER_CLASS"
        const val DIRTY_OTHER = "OTHER"
    }
}

/**
 * Shared state and reflection classification used by [IntegrationWorkerTraceExtension],
 * [IntegrationSpringTraceListener] and the shared-context JUnit `ClassOrderer`s.
 */
internal object IntegrationTraceState {
    private const val PG_MAX_CONNECTIONS = 400
    private const val PG_BOUNDARY_CEILING = 350

    private val seqCounter = AtomicInteger(0)
    private val pendingByClass = ConcurrentHashMap<Class<*>, PendingClassTrace>()
    private val capturedCtxIdByClass = ConcurrentHashMap<Class<*>, Int>()
    private val workerPid: Long = ProcessHandle.current().pid()
    private val directoryBoundaryLock = Any()
    private var lastObservedDirectoryState: DirectoryBoundaryState.Observed? = null

    private data class PendingClassTrace(
        val seq: Int,
        val classification: SharedContextClassification,
    )

    internal fun topLevelClass(clazz: Class<*>): Class<*> = generateSequence(clazz) { it.enclosingClass }.last()

    /**
     * Common group rule (§C): a concrete `*Test` class has `group = directSuperclass.simpleName`
     * iff its direct superclass is one of [MULTI_CLASS_SHARED_BASES] AND the concrete class itself
     * declares no `@TestPropertySource`.
     */
    internal fun classify(testClass: Class<*>): SharedContextClassification {
        val kind =
            when {
                SharedIntegrationContextBase::class.java.isAssignableFrom(testClass) -> SharedContextClassification.KIND_SHARED
                AnnotatedElementUtils.hasAnnotation(testClass, SpringBootTest::class.java) -> SharedContextClassification.KIND_DEDICATED
                else -> SharedContextClassification.KIND_NO_SBT
            }
        val directSuper = testClass.superclass
        val hasOwnPropertySource = testClass.getDeclaredAnnotation(TestPropertySource::class.java) != null
        val group =
            if (directSuper != null && directSuper in MULTI_CLASS_SHARED_BASES && !hasOwnPropertySource) {
                directSuper.simpleName
            } else {
                null
            }
        val dirty = dirtyClassification(testClass)
        return SharedContextClassification(kind = kind, group = group, dirty = dirty)
    }

    private fun dirtyClassification(testClass: Class<*>): String {
        val classDirty = AnnotatedElementUtils.findMergedAnnotation(testClass, DirtiesContext::class.java)
        val hasMethodDirty =
            generateSequence<Class<*>>(testClass) { it.superclass }
                .takeWhile { it != Any::class.java }
                .any { cls -> cls.declaredMethods.any { it.isAnnotationPresent(DirtiesContext::class.java) } }
        return when {
            hasMethodDirty -> SharedContextClassification.DIRTY_OTHER
            classDirty == null -> SharedContextClassification.DIRTY_NONE
            classDirty.classMode == DirtiesContext.ClassMode.AFTER_CLASS -> SharedContextClassification.DIRTY_AFTER_CLASS
            else -> SharedContextClassification.DIRTY_OTHER
        }
    }

    internal fun onBeforeAllTopLevel(topClass: Class<*>) {
        // Do NOT clear capturedCtxIdByClass here: on @TestInstance(PER_CLASS) suites, Spring's
        // prepareTestInstance runs BEFORE BeforeAllCallback.beforeAll and records ctxId first.
        pendingByClass[topClass] = PendingClassTrace(seq = seqCounter.incrementAndGet(), classification = classify(topClass))
    }

    /**
     * Records [ctxId] once per top-level class execution (`putIfAbsent`), returning `true` only on
     * the first `prepareTestInstance` call for [topClass].
     */
    internal fun recordFirstContextAccess(
        topClass: Class<*>,
        ctxId: Int,
    ): Boolean = capturedCtxIdByClass.putIfAbsent(topClass, ctxId) == null

    internal fun onAfterAllTopLevel(topClass: Class<*>) {
        E2eClean.unregisterActiveSharedContext(topClass)
        val pending = pendingByClass.remove(topClass) ?: return
        val ctxId = capturedCtxIdByClass.remove(topClass)?.toString() ?: "-"
        val pgCount = queryPgBoundaryIfStarted()
        val pgText = pgCount?.toString() ?: "NA"
        val c = pending.classification
        println(
            "[WORKER-TRACE] pid=$workerPid seq=${pending.seq} class=${topClass.name} " +
                "kind=${c.kind} group=${c.groupOrDash} dirty=${c.dirty} " +
                "ctxId=$ctxId pgBoundary=$pgText/$PG_MAX_CONNECTIONS",
        )
        val directoryState = DirectoryBoundaryGuard.readIfApplicable()
        println(DirectoryBoundaryGuard.formatTraceLine(workerPid, pending.seq, topClass.name, directoryState))
        val directoryFailure = evaluateDirectoryBoundary(topClass.name, pending.seq, directoryState)
        if (pgCount != null && pgCount > PG_BOUNDARY_CEILING) {
            throw AssertionError(
                "Class-boundary pg_stat_activity $pgCount/$PG_MAX_CONNECTIONS exceeded ceiling " +
                    "$PG_BOUNDARY_CEILING after ${topClass.name} (pid=$workerPid seq=${pending.seq})",
            )
        }
        if (directoryFailure != null) {
            throw AssertionError(directoryFailure)
        }
    }

    private fun evaluateDirectoryBoundary(
        className: String,
        seq: Int,
        current: DirectoryBoundaryState,
    ): String? =
        synchronized(directoryBoundaryLock) {
            val decision = DirectoryBoundaryGuard.evaluate(lastObservedDirectoryState, current, className, workerPid, seq)
            lastObservedDirectoryState = decision.nextRemembered
            decision.failureMessage
        }

    private fun queryPgBoundaryIfStarted(): Int? {
        if (!SharedE2e.isPostgresStarted) return null
        val pg = SharedE2e.postgres
        return DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM pg_stat_activity").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }
    }
}

/**
 * Autodetected JUnit Jupiter extension that traces every top-level test class executed in each
 * worker JVM without triggering Spring context initialization on `beforeAll`.
 */
class IntegrationWorkerTraceExtension :
    BeforeAllCallback,
    AfterAllCallback {
    override fun beforeAll(context: ExtensionContext) {
        val testClass = context.requiredTestClass
        if (testClass.enclosingClass != null) return
        IntegrationTraceState.onBeforeAllTopLevel(testClass)
    }

    override fun afterAll(context: ExtensionContext) {
        val testClass = context.requiredTestClass
        if (testClass.enclosingClass != null) return
        IntegrationTraceState.onAfterAllTopLevel(testClass)
    }
}

/**
 * Spring `TestExecutionListener` registered via `META-INF/spring.factories` at `LOWEST_PRECEDENCE`
 * (after `DependencyInjectionTestExecutionListener`). Captures the active `ApplicationContext`
 * identity once per top-level class and synchronizes shared-context caches/pools on entry and across
 * destructive [E2eClean] resets.
 */
class IntegrationSpringTraceListener : AbstractTestExecutionListener() {
    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    override fun prepareTestInstance(testContext: TestContext) {
        val topClass = IntegrationTraceState.topLevelClass(testContext.testClass)
        val appCtx = testContext.applicationContext
        val ctxId = System.identityHashCode(appCtx)
        if (IntegrationTraceState.recordFirstContextAccess(topClass, ctxId)) {
            ensureJulBridgeInstalled()
            if (SharedIntegrationContextBase::class.java.isAssignableFrom(topClass)) {
                syncApplicationStateWithDatabase(appCtx)
                E2eClean.registerActiveSharedContext(topClass, appCtx)
            } else {
                resyncAuthProviderRegistry(appCtx)
            }
        }
    }

    /**
     * With `spring.test.context.cache.maxSize=1`, inserting a new context evicts and closes the
     * previous context AFTER the new context booted. Closing the evicted context runs
     * `LogbackLoggingSystem.cleanUp()`, which uninstalls `SLF4JBridgeHandler` for the whole JVM.
     * Reinstalling it here restores JUL-to-SLF4J bridging (e.g. pgjdbc `FE=> Bind` diagnostics).
     */
    private fun ensureJulBridgeInstalled() {
        val bridge = runCatching { Class.forName("org.slf4j.bridge.SLF4JBridgeHandler") }.getOrNull() ?: return
        val isInstalled = bridge.getMethod("isInstalled").invoke(null) as Boolean
        if (!isInstalled) {
            bridge.getMethod("removeHandlersForRootLogger").invoke(null)
            bridge.getMethod("install").invoke(null)
        }
    }

    override fun afterTestClass(testContext: TestContext) {
        if (testContext.testClass.enclosingClass == null) {
            E2eClean.unregisterActiveSharedContext(testContext.testClass)
        }
    }
}

/**
 * Default JUnit `ClassOrderer` for `tests/integration-tests`: groups concrete classes sharing one of
 * [MULTI_CLASS_SHARED_BASES] contiguously, placing clean members before `@DirtiesContext` members
 * and sorting lexicographically by FQN within each bucket.
 */
class SharedContextClassOrderer : ClassOrderer {
    override fun orderClasses(context: ClassOrdererContext) {
        context.classDescriptors.sortWith(COMPARATOR)
    }

    companion object {
        internal val COMPARATOR: Comparator<ClassDescriptor> =
            compareBy<ClassDescriptor>(
                { descriptor -> groupSortKey(descriptor.testClass) },
                { descriptor -> IntegrationTraceState.classify(descriptor.testClass).isDirty },
                { descriptor -> descriptor.testClass.name },
            )

        internal fun groupSortKey(testClass: Class<*>): String {
            val group = IntegrationTraceState.classify(testClass).group
            return if (group != null) "0:$group" else "1:${testClass.name}"
        }
    }
}

/**
 * Reverses member FQN order inside every shared multi-class group while preserving group contiguity
 * and clean-before-dirty ordering (used for §B/§E neighbor-order verification).
 */
class SharedContextReverseMemberOrderer : ClassOrderer {
    override fun orderClasses(context: ClassOrdererContext) {
        context.classDescriptors.sortWith(COMPARATOR)
    }

    companion object {
        internal val COMPARATOR: Comparator<ClassDescriptor> =
            compareBy<ClassDescriptor>(
                { descriptor -> SharedContextClassOrderer.groupSortKey(descriptor.testClass) },
                { descriptor -> IntegrationTraceState.classify(descriptor.testClass).isDirty },
            ).thenByDescending { descriptor -> descriptor.testClass.name }
    }
}

/**
 * Explicit 3-class orderer for the §E isolation sandwich witness:
 * `WorkspaceIsolationSweepTest` (0) -> `SuperAdminRecoveryE2eTest` (1) ->
 * `WorkspaceIsolationIntegrationTest` (2), followed by any other classes in FQN order.
 */
class IsolationSandwichClassOrderer : ClassOrderer {
    override fun orderClasses(context: ClassOrdererContext) {
        context.classDescriptors.sortWith(COMPARATOR)
    }

    companion object {
        private val PINNED_ORDER: Map<String, Int> =
            mapOf(
                "co.datapipelines.integration.WorkspaceIsolationSweepTest" to 0,
                "co.datapipelines.integration.SuperAdminRecoveryE2eTest" to 1,
                "co.datapipelines.integration.WorkspaceIsolationIntegrationTest" to 2,
            )

        internal val COMPARATOR: Comparator<ClassDescriptor> =
            compareBy<ClassDescriptor>(
                { descriptor -> PINNED_ORDER[descriptor.testClass.name] ?: Int.MAX_VALUE },
                { descriptor -> descriptor.testClass.name },
            )
    }
}
