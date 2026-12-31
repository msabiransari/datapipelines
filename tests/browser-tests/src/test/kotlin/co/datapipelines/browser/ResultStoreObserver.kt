package co.datapipelines.browser

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import org.springframework.aop.framework.AopProxyUtils
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Counts the reads and writes the running server makes on its one `resultStore` bean (#1354-r2.9). Every object
 * reachable from the server's singletons that keeps the bean in a field is given the counting instance instead, so no
 * production caller goes around the counter; [requireEveryHolderObserved] fails when one still does.
 */
internal class ResultStoreObserver(
    private val context: ApplicationContext,
    private val count: AtomicLong,
) {
    private class Holder(
        val owner: Any,
        val field: Field,
    ) {
        override fun toString(): String = "${owner.javaClass.name}.${field.name}"
    }

    private val store: Any = context.getBean("resultStore")
    private val storeType = Class.forName("co.datapipelines.executor.ResultStore")
    private val counting: Any =
        Proxy.newProxyInstance(storeType.classLoader, arrayOf(storeType)) { _, method, args ->
            if (method.name in CONTENT_OPERATIONS) count.incrementAndGet()
            try {
                method.invoke(store, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    private val observed = mutableListOf<Holder>()

    fun connect() {
        holdersOf(store).forEach { holder ->
            holder.field.set(holder.owner, counting)
            observed += holder
        }
        requireEveryHolderObserved()
    }

    fun disconnect() {
        observed.forEach { it.field.set(it.owner, store) }
        observed.clear()
    }

    fun requireEveryHolderObserved() {
        withClue("objects that keep an unobserved result store") { holdersOf(store).map(Holder::toString).shouldBeEmpty() }
        val owners = holdersOf(counting).map { it.owner }
        withClue("beans the running server reads or writes results through") {
            HOLDER_BEANS.filter { name -> owners.any { it === singleton(name) } } shouldContainAll HOLDER_BEANS
        }
    }

    private fun singleton(name: String): Any? =
        (context as ConfigurableApplicationContext).beanFactory.getSingleton(name)?.let { AopProxyUtils.getSingletonTarget(it) ?: it }

    /** Every object reachable from the singletons through the application's own classes with a field that is [instance]. */
    private fun holdersOf(instance: Any): List<Holder> {
        val seen: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
        val pending = ArrayDeque<Any>()

        fun visit(value: Any?) {
            when {
                value == null || value === store || value === counting -> Unit
                value is Map<*, *> -> runCatching { value.values.toList() }.getOrDefault(emptyList()).forEach(::visit)
                value is Collection<*> -> runCatching { value.toList() }.getOrDefault(emptyList()).forEach(::visit)
                value is Array<*> -> value.forEach(::visit)
                isApplicationObject(value) && seen.add(value) -> pending.addLast(value)
            }
        }

        context.beanDefinitionNames.forEach { visit(singleton(it)) }
        val found = mutableListOf<Holder>()
        while (pending.isNotEmpty()) {
            val owner = pending.removeFirst()
            instanceFields(owner.javaClass).forEach { field ->
                val value = field.get(owner)
                if (value === instance) found += Holder(owner, field) else visit(value)
            }
        }
        return found
    }

    private fun isApplicationObject(value: Any): Boolean =
        APPLICATION_PREFIXES.any { value.javaClass.name.startsWith(it) } && !value.javaClass.name.startsWith(TEST_PREFIX)

    private fun instanceFields(type: Class<*>): List<Field> =
        generateSequence<Class<*>>(type) { it.superclass }
            .takeWhile { it != Any::class.java }
            .filter { level -> APPLICATION_PREFIXES.any { level.name.startsWith(it) } }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
            .onEach { it.isAccessible = true }
            .toList()

    private companion object {
        const val TEST_PREFIX = "co.datapipelines.browser."
        val APPLICATION_PREFIXES = listOf("co.datapipelines.", "kotlin.")

        /** The beans the server's own wiring hands the store to (`EngineConfiguration`, `WebSurfaceConfiguration`). */
        val HOLDER_BEANS =
            listOf(
                "pipelineExecutorBean",
                "executionResults",
                "resultFillCoordinator",
                "resultWaiterRecovery",
                "resultRetentionCleanup",
                "subPipelineRunner",
                "executionStreamLauncher",
                "recordingExecutionRunner",
            )

        /** Every operation that writes, reads or drops stored content; `recheckPolicy` only runs at startup. */
        val CONTENT_OPERATIONS =
            setOf(
                "materialize",
                "materializeRows",
                "materializeFill",
                "materializeFillRows",
                "describe",
                "page",
                "verifyComplete",
                "discard",
            )
    }
}
