package co.datapipelines.integration

import org.springframework.beans.factory.config.BeanPostProcessor
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The ONLY positive registration of result sharing (#1288 A.1): a synthetic F01-like decision over published runs of
 * the pipelines under [SHARED_ROOT], for deterministic bounded reads this suite itself reviewed. It stands in for the
 * application's `resultSharingProvider` bean; the request, the planner, the pointer, the binding and every reader
 * around it are the real ones.
 *
 * A proxy over the production interface, because the executor module is not on this module's compile classpath (the
 * shape `PermissionSeamE2eTest` and `PipelineCommitResultLossIntegrationTest` use).
 */
class SyntheticReusePolicy : BeanPostProcessor {
    override fun postProcessAfterInitialization(
        bean: Any,
        beanName: String,
    ): Any =
        when (beanName) {
            "resultSharingProvider" -> proxy()
            "resultRestoreGuard" -> wrapGuard(bean)
            "resultStore" -> wrapStore(bean)
            else -> bean
        }

    /** Who a key's caller is to the policy: the facts a real context provider would resolve per call. */
    data class Subject(
        val principal: String = "principal-1",
        val actor: String = "actor-1",
        val tenant: String = "tenant-1",
        val role: String = "reader",
        val contextRevision: String = "1",
    )

    companion object {
        const val SHARED_ROOT = "r02shared/"
        private const val PACKAGE = "co.datapipelines.executor"

        /** One operation identity for every published path of this suite, so only the resolved graph tells two apart. */
        private const val OPERATION = "synthetic-read"

        val subjects = ConcurrentHashMap<UUID, Subject>()

        @Volatile
        var policyVersion = 1

        @Volatile
        var generation = 1L

        /** The live authorization, asked on every binding and every read. An unknown caller is denied. */
        @Volatile
        var revoked: Set<UUID> = emptySet()

        /** People of the workspace the policy also lets read any unrevoked subject's result, on the application's routes. */
        @Volatile
        var operators: Set<UUID> = emptySet()

        val decisions = AtomicInteger()

        /** How often a rotated cache epoch asked the application for new generations, and what it answers (#1289 D6). */
        val reconciliations = AtomicInteger()

        @Volatile
        var reconciles = true

        /** Withdraws every grant once this many decisions were made: access lost while a download is being written. */
        @Volatile
        var revokeAfter = Int.MAX_VALUE

        /** Forces `ResultRestoreGuard.requireReady` to fail with a `DataAccessException` (#1288 D2 lookup fallback). */
        @Volatile
        var failLookup = false

        /** Forces the next `ResultStore` read/write call to throw a `RedisSystemException` carrying this diagnostic text (D5). */
        @Volatile
        var failStoreMessage: String? = null

        /** Every call sees newer data than the one before it: a computation that can never catch up (#1289 churn). */
        @Volatile
        var restless = false

        /** Redis refuses to delete stored results (#1289 interrupted cleanup). */
        @Volatile
        var failDiscard = false

        /** Hook invoked right after `ResultStore.page` returns, given the requested offset (D4 mid-stream corruption). */
        @Volatile
        var afterPageRead: ((Long) -> Unit)? = null

        fun reset() {
            revokeAfter = Int.MAX_VALUE
            failLookup = false
            failStoreMessage = null
            restless = false
            failDiscard = false
            afterPageRead = null
            subjects.clear()
            policyVersion = 1
            generation = 1L
            revoked = emptySet()
            operators = emptySet()
            decisions.set(0)
            reconciliations.set(0)
            reconciles = true
        }

        private val moved = AtomicLong(FAR)
        private const val FAR = 1_000_000L

        private fun type(name: String): Class<*> = Class.forName("$PACKAGE.$name")

        private fun proxy(): Any {
            val contract = type("ResultSharingProvider")
            return Proxy.newProxyInstance(contract.classLoader, arrayOf(contract)) { _, method, args ->
                when (method.name) {
                    "grant" -> {
                        grant(args[0])
                    }

                    "currentGenerations" -> {
                        generations()
                    }

                    "reconcileAfterRestore" -> {
                        reconciliations.incrementAndGet()
                        reconciles
                    }

                    "authorize" -> {
                        if (args.size ==
                            3
                        ) {
                            authorize(args[1], args[2])
                        } else {
                            authorize(requireNotNull(args[0].read("pins")), args[1])
                        }
                    }

                    else -> {
                        objectMethod(method, args)
                    }
                }
            }
        }

        private fun wrapGuard(bean: Any): Any {
            val contract = type("ResultRestoreGuard")
            return Proxy.newProxyInstance(contract.classLoader, arrayOf(contract)) { _, method, args ->
                if (method.name.startsWith("requireReady") && failLookup) {
                    throw org.springframework.dao.DataAccessResourceFailureException("synthetic authority lookup failure")
                }
                invokeDelegate(bean, method, args)
            }
        }

        private fun wrapStore(bean: Any): Any {
            val contract = type("ResultStore")
            return Proxy.newProxyInstance(contract.classLoader, arrayOf(contract)) { _, method, args ->
                val diag = failStoreMessage
                if (diag != null && method.name in STORE_FAILURE_METHODS) {
                    throw Class
                        .forName("org.springframework.data.redis.RedisSystemException")
                        .getConstructor(String::class.java, Throwable::class.java)
                        .newInstance(diag, RuntimeException(diag)) as Throwable
                }
                if (failDiscard && method.name.startsWith("discard")) {
                    throw org.springframework.dao.DataAccessResourceFailureException("synthetic discard failure")
                }
                val result = invokeDelegate(bean, method, args)
                if (method.name == "page") (args?.getOrNull(1) as? Long)?.let { afterPageRead?.invoke(it) }
                result
            }
        }

        private fun invokeDelegate(
            target: Any,
            method: Method,
            args: Array<Any?>?,
        ): Any? =
            try {
                if (args == null) method.invoke(target) else method.invoke(target, *args)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }

        private val STORE_FAILURE_METHODS =
            setOf("describe", "verifyComplete", "page", "materialize", "materializeFill", "materializeRows", "materializeFillRows")

        private fun objectMethod(
            method: Method,
            args: Array<Any?>?,
        ): Any? =
            when (method.name) {
                "equals" -> args?.firstOrNull() === this
                "hashCode" -> System.identityHashCode(this)
                else -> "SyntheticReusePolicy"
            }

        private fun generations(): Map<String, Long> =
            mapOf(
                "data" to if (restless) moved.incrementAndGet() else generation,
                "visibility" to 1L,
            )

        private fun grant(request: Any): Any? {
            val pins = request.read("resultAccess") ?: return null
            val pipeline = requireNotNull(request.read("pipeline")).read("name").toString()
            val subject = subjects[pins.read("callerId") as UUID]
            if (!pipeline.startsWith(SHARED_ROOT) || subject == null) return null
            return type("ResultSharingGrant")
                .constructors
                .single { it.parameterCount == 3 }
                .newInstance(pins(pins, subject), identity(subject).mapValues { text(it.value) }, generations())
        }

        private fun identity(subject: Subject): Map<String, String> =
            mapOf(
                "installation_id" to "installation-1",
                "restore_epoch" to "1",
                "operation_id" to OPERATION,
                "operation_version" to "1",
                "policy_id" to "synthetic-policy",
                "policy_version" to policyVersion.toString(),
                "principal" to subject.principal,
                "actual_actor" to subject.actor,
                "scope" to "tenant:${subject.tenant}",
                "active_role" to subject.role,
                "context_revision" to subject.contextRevision,
                "client" to "client-1",
                "channel" to "api",
                "audience" to "system",
                "visibility_revisions" to "1",
                "filters" to "",
                "ordering" to "id",
                "after_id" to "",
                "business_cursor" to "",
                "eviction_generation" to "1",
            )

        /** The surface's own pins with the decision's tenant and revision added. */
        private fun pins(
            from: Any,
            subject: Subject,
        ): Any =
            type("ResultAccessPins")
                .constructors
                .single { !it.isSynthetic && it.parameterCount == PIN_FIELDS.size }
                .newInstance(
                    *PIN_FIELDS
                        .map { field ->
                            when (field) {
                                "scope" -> mapOf("tenant" to subject.tenant)
                                "revisions" -> mapOf("context" to subject.contextRevision)
                                else -> from.read(field)
                            }
                        }.toTypedArray(),
                )

        /** Allowed only while the reader is a known, unrevoked subject with the very scope the result was bound under. */
        private fun authorize(
            pins: Any,
            reader: Any,
        ): Any {
            val decision = decisions.incrementAndGet()
            val caller = pins.read("callerId") as UUID
            val subject = subjects[caller]
            val allowed =
                decision <= revokeAfter &&
                    (reader.read("principalId") == caller || reader.read("principalId") in operators) &&
                    caller !in revoked &&
                    subject != null &&
                    pins.read("scope") == mapOf("tenant" to subject.tenant) &&
                    pins.read("revisions") == mapOf("context" to subject.contextRevision)
            val name = if (allowed) "ALLOWED" else "DENIED"
            return type("ResultAccessDecision").enumConstants.single { (it as Enum<*>).name == name }
        }

        private fun text(value: String): Any = type("IdentityValue\$Text").getConstructor(String::class.java).newInstance(value)

        private fun Any.read(property: String): Any? =
            javaClass.getMethod("get" + property.replaceFirstChar(Char::uppercaseChar)).invoke(this)

        private val PIN_FIELDS =
            listOf(
                "callerId",
                "actorId",
                "workspaceId",
                "audience",
                "method",
                "normalizedRoute",
                "operationId",
                "operationVersion",
                "scope",
                "revisions",
                "keyId",
                "policyGranted",
            )
    }
}
