package co.datapipelines.integration

import org.springframework.beans.factory.config.BeanPostProcessor
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
    ): Any = if (beanName == "resultSharingProvider") proxy() else bean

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

        /** Withdraws every grant once this many decisions were made: access lost while a download is being written. */
        @Volatile
        var revokeAfter = Int.MAX_VALUE

        fun reset() {
            revokeAfter = Int.MAX_VALUE
            subjects.clear()
            policyVersion = 1
            generation = 1L
            revoked = emptySet()
            operators = emptySet()
            decisions.set(0)
        }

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

        private fun objectMethod(
            method: Method,
            args: Array<Any?>?,
        ): Any? =
            when (method.name) {
                "equals" -> args?.firstOrNull() === this
                "hashCode" -> System.identityHashCode(this)
                else -> "SyntheticReusePolicy"
            }

        private fun generations(): Map<String, Long> = mapOf("data" to generation, "visibility" to 1L)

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
