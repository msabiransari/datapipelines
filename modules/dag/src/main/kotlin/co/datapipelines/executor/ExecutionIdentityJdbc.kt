package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.IdentityStatementScope
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Gives each coroutine worker its own JDBC window, including on cancellation and when unwinding a lease. */
internal class ExecutionIdentityJdbc private constructor(
    private val identity: IdentityBind,
) : AbstractCoroutineContextElement(Key),
    ThreadContextElement<AutoCloseable> {
    override fun updateThreadContext(context: CoroutineContext): AutoCloseable = IdentityStatementScope.enterJdbc(identity)

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: AutoCloseable,
    ) = oldState.close()

    companion object Key : CoroutineContext.Key<ExecutionIdentityJdbc> {
        fun forIdentity(identity: IdentityBind?): CoroutineContext = identity?.let(::ExecutionIdentityJdbc) ?: EmptyCoroutineContext
    }
}
