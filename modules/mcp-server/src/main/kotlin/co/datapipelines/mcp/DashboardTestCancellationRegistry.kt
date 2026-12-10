package co.datapipelines.mcp

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.Permission
import co.datapipelines.auth.ScopeMatrix
import io.modelcontextprotocol.spec.McpError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.math.BigInteger
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Live dashboard test calls on this server instance, indexed by the authenticated key and the typed wire ID. */
class DashboardTestCancellationRegistry {
    private val live = ConcurrentHashMap<Key, Handle>()

    private data class Namespace(
        val workspaceId: UUID,
        val keyId: String,
    )

    private data class Key(
        val namespace: Namespace,
        val id: RequestId,
    )

    private sealed interface RequestId {
        data class Text(
            val value: String,
        ) : RequestId

        data class Number(
            val value: BigInteger,
        ) : RequestId

        companion object {
            fun from(value: Any?): RequestId? =
                when (value) {
                    is String -> Text(value)
                    is Int, is Long, is BigInteger -> Number(BigInteger(value.toString()))
                    else -> null
                }
        }
    }

    /** A generation is removed by its owner when the logical result is final. */
    class Handle internal constructor(
        private val remove: (Handle) -> Unit,
    ) : AutoCloseable {
        private val signal = CompletableDeferred<Long>()
        val cancelled: Deferred<Long> get() = signal

        internal fun cancel() {
            signal.complete(System.nanoTime())
        }

        override fun close() = remove(this)
    }

    internal fun register(
        ctx: McpToolContext,
        requestId: Any?,
    ): Handle {
        val owner = namespace(ctx)
        val id = RequestId.from(requestId)
        if (owner == null || id == null) return Handle {}
        val key = Key(owner, id)
        val handle = Handle { live.remove(key, it) }
        if (live.putIfAbsent(key, handle) != null) {
            throw McpError.builder(INVALID_REQUEST).message("A dashboard test with this request ID is already active.").build()
        }
        return handle
    }

    internal fun cancel(
        ctx: McpToolContext,
        requestId: Any?,
    ) {
        val owner = namespace(ctx) ?: return
        val text = (requestId as? String)?.takeIf(UUID_SHAPE::matches) ?: return
        if (ScopeMatrix.allowed(ctx.principal, Permission.DASHBOARD_VIEW_AS, ctx.principal.workspace) !=
            ScopeMatrix.Decision.Allowed
        ) {
            return
        }
        live[Key(owner, RequestId.Text(text))]?.cancel()
    }

    internal val activeHandles: Int get() = live.size

    private fun namespace(ctx: McpToolContext): Namespace? {
        val principal = ctx.principal
        if (principal.authMethod != AuthMethod.API_KEY || principal.keyKind != ApiKeyKind.MCP) return null
        val workspace = principal.workspace ?: return null
        return principal.keyId?.let { Namespace(workspace.id, it) }
    }

    internal companion object {
        fun isLegalId(id: Any?): Boolean = RequestId.from(id) != null

        private const val INVALID_REQUEST = -32600
        private val UUID_SHAPE = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    }
}
